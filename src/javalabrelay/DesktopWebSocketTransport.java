package javalabrelay;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import javax.net.ssl.SSLSocketFactory;

/**
 * A from-scratch RFC 6455 WebSocket client for ordinary JVMs, built on
 * nothing but core-JDK sockets (TLS included, for wss:// URIs). Java 8 has
 * no built-in WebSocket client -- that arrived in Java 11 -- and the
 * javalab projects promise to need nothing beyond the JDK, so the
 * handshake and framing live here, shared with the reference server
 * through {@link WebSocketFrames}.
 *
 * <p>The opening handshake is one HTTP/1.1 request: an Upgrade to
 * websocket carrying a random base64 key, answered by a 101 whose
 * Sec-WebSocket-Accept must equal a SHA-1 digest of that key and the
 * protocol GUID -- proof the server actually speaks WebSocket rather than
 * being an HTTP endpoint blindly echoing headers.</p>
 *
 * @author dylan
 */
public final class DesktopWebSocketTransport implements RelayTransport
{
  /**
   * How long connection establishment and the handshake may take.
   */
  private static final int CONNECT_TIMEOUT_MS = 10_000;

  private final URI uri;
  private final Dispatcher dispatcher;

  private Listener listener;
  private Socket socket;
  private InputStream in;
  private OutputStream out;
  private Thread readerThread;
  private volatile boolean closed = false;

  /**
   * Prepares a transport for one relay URI. Nothing touches the network
   * until {@link #connect()}.
   *
   * @param uri        the ws:// or wss:// relay endpoint
   * @param dispatcher where listener callbacks are delivered
   */
  public DesktopWebSocketTransport( URI uri, Dispatcher dispatcher )
  {
    this.uri = uri;
    this.dispatcher = dispatcher;
  }

  @Override
  public void setListener( Listener listener )
  {
    this.listener = listener;
  }

  /**
   * Opens the socket (TLS for wss), performs the upgrade handshake, and
   * starts the reader thread. Returns once traffic may flow.
   *
   * @throws IOException if the relay is unreachable or not a WebSocket
   */
  @Override
  public void connect() throws IOException
  {
    boolean secure = "wss".equalsIgnoreCase( uri.getScheme() );
    if ( !secure && !"ws".equalsIgnoreCase( uri.getScheme() ) )
      throw new IOException( "not a WebSocket URI: " + uri );

    String host = uri.getHost();
    int port = ( uri.getPort() != -1 ) ? uri.getPort() : ( secure ? 443 : 80 );
    String path = ( uri.getRawPath() == null || uri.getRawPath().isEmpty() )
                ? "/" : uri.getRawPath();
    if ( uri.getRawQuery() != null )
      path += "?" + uri.getRawQuery();

    socket = secure
           ? SSLSocketFactory.getDefault().createSocket( host, port )
           : new Socket( host, port );
    socket.setSoTimeout( CONNECT_TIMEOUT_MS ); // bounded handshake only
    socket.setTcpNoDelay( true );

    in = new BufferedInputStream( socket.getInputStream() );
    out = new BufferedOutputStream( socket.getOutputStream() );

    performHandshake( host, port, path );

    socket.setSoTimeout( 0 ); // traffic may now idle indefinitely

    readerThread = new Thread( this::readLoop, "relay-ws-reader" );
    readerThread.setDaemon( true );
    readerThread.start();
  }

  /**
   * Sends the upgrade request and verifies the 101 response.
   */
  private void performHandshake( String host, int port, String path )
      throws IOException
  {
    String key = WebSocketFrames.randomHandshakeKey();

    String request = "GET " + path + " HTTP/1.1\r\n"
                   + "Host: " + host + ":" + port + "\r\n"
                   + "Upgrade: websocket\r\n"
                   + "Connection: Upgrade\r\n"
                   + "Sec-WebSocket-Key: " + key + "\r\n"
                   + "Sec-WebSocket-Version: 13\r\n"
                   + "\r\n";
    out.write( request.getBytes( StandardCharsets.US_ASCII ) );
    out.flush();

    String statusLine = readHeaderLine();
    if ( statusLine == null || !statusLine.contains( " 101 " ) )
      throw new IOException( "relay refused the WebSocket upgrade: " + statusLine );

    String acceptSeen = null;
    String header;
    while ( ( header = readHeaderLine() ) != null && !header.isEmpty() )
    {
      int colon = header.indexOf( ':' );
      if ( colon > 0 )
      {
        String name = header.substring( 0, colon ).trim();
        if ( "Sec-WebSocket-Accept".equalsIgnoreCase( name ) )
          acceptSeen = header.substring( colon + 1 ).trim();
      }
    }

    String acceptWanted = WebSocketFrames.acceptKeyFor( key );
    if ( !acceptWanted.equals( acceptSeen ) )
      throw new IOException( "handshake accept mismatch: not a WebSocket server?" );
  }

  /**
   * Reads one CRLF-terminated handshake header line, byte by byte --
   * a buffered reader would read past the headers into frame data.
   */
  private String readHeaderLine() throws IOException
  {
    StringBuilder line = new StringBuilder();
    int b;
    while ( ( b = in.read() ) >= 0 )
    {
      if ( b == '\r' )
        continue;
      if ( b == '\n' )
        return line.toString();
      line.append( (char) b );
    }
    return null;
  }

  /**
   * The reader thread: assembles text messages (answering pings inline)
   * and delivers them through the dispatcher until the pipe ends.
   */
  private void readLoop()
  {
    String reason = "connection closed";
    try
    {
      while ( !closed )
      {
        String message = WebSocketFrames.readText( in, out, true );
        if ( message == null )
          break; // server sent a close frame

        final String delivered = message;
        dispatcher.run( () -> listener.onText( delivered ) );
      }
    }
    catch ( IOException ex )
    {
      reason = closed ? "connection closed" : "connection lost: " + ex.getMessage();
    }

    boolean announce = !closed;
    closed = true;
    quietlyCloseSocket();

    if ( announce )
    {
      final String finalReason = reason;
      dispatcher.run( () -> listener.onClosed( finalReason ) );
    }
  }

  @Override
  public void sendText( String message ) throws IOException
  {
    if ( closed )
      throw new IOException( "transport is closed" );

    synchronized ( this )
    {
      WebSocketFrames.writeText( out, message, true ); // clients mask
    }
  }

  @Override
  public void close()
  {
    if ( closed )
      return;
    closed = true;

    try
    {
      synchronized ( this )
      {
        WebSocketFrames.writeFrame( out, WebSocketFrames.OP_CLOSE,
                                    new byte[0], true );
      }
    }
    catch ( IOException ex )
    {
      // the pipe is going away regardless
    }
    quietlyCloseSocket();
  }

  /**
   * Closes the socket without letting cleanup failures matter.
   */
  private void quietlyCloseSocket()
  {
    try
    {
      if ( socket != null )
        socket.close();
    }
    catch ( IOException ex )
    {
      // nothing useful to do with a failed close
    }
  }
}
