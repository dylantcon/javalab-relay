package javalabrelay;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The reference implementation of the javalab relay: a core-JDK WebSocket
 * server speaking the protocol in PROTOCOL.md, suitable for running
 * behind a TLS-terminating reverse proxy (nginx forwarding
 * {@code wss://javalab.dconn.dev/relay} to this process's plain-ws port).
 * <p>
 * It provides the two services every javalab app shares:
 * <ul>
 *   <li><b>pair</b> -- rooms of two, namespaced per application, with
 *       verbatim line forwarding between the pair;</li>
 *   <li><b>fetch</b> -- proxied HTTP GET with the guard rails an open
 *       proxy needs: http/https only, private/loopback addresses refused
 *       (re-checked on every redirect hop), bounded size and time.</li>
 * </ul>
 * Plain HTTP requests (no Upgrade header) receive a one-line health-check
 * response, so a load balancer can probe it.
 * <p>
 * Usage: {@code java javalabrelay.ReferenceRelayServer [port]}
 * (default 8765). Pass {@code --allow-private} only in development, to
 * permit fetching from localhost.
 *
 * @author dylan
 */
public class ReferenceRelayServer
{
  /**
   * The default listening port; nginx proxies the public endpoint here.
   */
  public static final int DEFAULT_PORT = 8765;

  /**
   * The most body bytes one fetch may return.
   */
  private static final int FETCH_MAX_BYTES = 2 * 1024 * 1024;

  /**
   * Connect/read timeouts for proxied fetches.
   */
  private static final int FETCH_TIMEOUT_MS = 10_000;

  /**
   * How many redirect hops a fetch will follow (each re-validated).
   */
  private static final int FETCH_MAX_REDIRECTS = 5;

  /**
   * Base64 chunk granularity for fetch bodies (6 KiB of raw body per
   * frame keeps frames far below the codec's 1 MiB ceiling).
   */
  private static final int FETCH_CHUNK_BYTES = 6 * 1024;

  /**
   * Rooms by "appId/roomCode". Guarded by its own monitor.
   */
  private final Map<String, Room> rooms = new HashMap<>();

  private final ServerSocket serverSocket;
  private final boolean allowPrivateFetch;

  /**
   * One room: the opener and, once joined, the guest.
   */
  private static final class Room
  {
    final String key;
    ClientHandler host;
    ClientHandler guest;

    Room( String key, ClientHandler host )
    {
      this.key = key;
      this.host = host;
    }
  }

  /**
   * Binds the server.
   *
   * @param port              the port to listen on (0 for ephemeral)
   * @param allowPrivateFetch true to let fetch reach private addresses
   *                          (development only!)
   * @throws IOException if the port cannot be bound
   */
  public ReferenceRelayServer( int port, boolean allowPrivateFetch )
      throws IOException
  {
    this.serverSocket = new ServerSocket( port );
    this.allowPrivateFetch = allowPrivateFetch;
  }

  /**
   * The port actually bound (useful with port 0 in tests).
   *
   * @return the listening port
   */
  public int getPort()
  {
    return serverSocket.getLocalPort();
  }

  /**
   * Accepts clients until the server socket closes. Each client gets a
   * thread; at javalab scale that is plenty.
   */
  public void run()
  {
    System.out.println( "JavalabRelay listening on port " + getPort() );
    while ( true )
    {
      try
      {
        Socket client = serverSocket.accept();
        client.setTcpNoDelay( true );
        Thread worker = new Thread( new ClientHandler( client ),
                                    "relay-client-" + client.getPort() );
        worker.setDaemon( true );
        worker.start();
      }
      catch ( IOException ex )
      {
        System.out.println( "accept loop ended: " + ex.getMessage() );
        return;
      }
    }
  }

  /**
   * Starts the accept loop on a daemon thread (for embedding in tests).
   */
  public void runInBackground()
  {
    Thread acceptor = new Thread( this::run, "relay-acceptor" );
    acceptor.setDaemon( true );
    acceptor.start();
  }

  /**
   * Stops accepting (in-flight clients finish on their own threads).
   */
  public void shutdown()
  {
    try
    {
      serverSocket.close();
    }
    catch ( IOException ex )
    {
      // closing is best-effort
    }
  }

  /**
   * Entry point.
   *
   * @param args optional: port, and --allow-private for development
   * @throws IOException if the port cannot be bound
   */
  public static void main( String[] args ) throws IOException
  {
    int port = DEFAULT_PORT;
    boolean allowPrivate = false;

    for ( String arg : args )
    {
      if ( "--allow-private".equals( arg ) )
        allowPrivate = true;
      else
        port = Integer.parseInt( arg );
    }

    new ReferenceRelayServer( port, allowPrivate ).run();
  }

  // ------------------------------------------------------------------
  // Per-connection handling
  // ------------------------------------------------------------------

  /**
   * One connected client: handshake, then the message loop.
   */
  private final class ClientHandler implements Runnable
  {
    private final Socket socket;
    private InputStream in;
    private OutputStream out;

    private String appId;
    private Room room;

    ClientHandler( Socket socket )
    {
      this.socket = socket;
    }

    @Override
    public void run()
    {
      try
      {
        in = new BufferedInputStream( socket.getInputStream() );
        out = new BufferedOutputStream( socket.getOutputStream() );

        if ( !performHandshake() )
          return; // plain HTTP probe, already answered

        messageLoop();
      }
      catch ( IOException ex )
      {
        // connection died; fall through to cleanup
      }
      finally
      {
        leaveRoom();
        closeQuietly();
      }
    }

    /**
     * Answers the HTTP request that opens every WebSocket: a 101 upgrade
     * when the client asks for one, or a health-check 200 otherwise.
     *
     * @return true if the connection is now a WebSocket
     */
    private boolean performHandshake() throws IOException
    {
      String requestLine = readHeaderLine();
      if ( requestLine == null )
        return false;

      String websocketKey = null;
      boolean upgrade = false;

      String header;
      while ( ( header = readHeaderLine() ) != null && !header.isEmpty() )
      {
        int colon = header.indexOf( ':' );
        if ( colon < 0 )
          continue;
        String name = header.substring( 0, colon ).trim()
                            .toLowerCase( Locale.ROOT );
        String value = header.substring( colon + 1 ).trim();

        if ( "sec-websocket-key".equals( name ) )
          websocketKey = value;
        if ( "upgrade".equals( name )
          && "websocket".equalsIgnoreCase( value ) )
          upgrade = true;
      }

      if ( !upgrade || websocketKey == null )
      {
        String body = "JavalabRelay OK\n";
        String response = "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: text/plain\r\n"
                        + "Content-Length: " + body.length() + "\r\n"
                        + "Connection: close\r\n\r\n" + body;
        out.write( response.getBytes( StandardCharsets.US_ASCII ) );
        out.flush();
        return false;
      }

      String response = "HTTP/1.1 101 Switching Protocols\r\n"
                      + "Upgrade: websocket\r\n"
                      + "Connection: Upgrade\r\n"
                      + "Sec-WebSocket-Accept: "
                      + WebSocketFrames.acceptKeyFor( websocketKey ) + "\r\n"
                      + "\r\n";
      out.write( response.getBytes( StandardCharsets.US_ASCII ) );
      out.flush();
      return true;
    }

    /**
     * Reads one CRLF-terminated header line, byte by byte.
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
     * The protocol loop: HELLO first, then services until the pipe ends.
     */
    private void messageLoop() throws IOException
    {
      while ( true )
      {
        String message = WebSocketFrames.readText( in, out, false );
        if ( message == null )
          return; // client sent close

        String keyword = firstWord( message );
        String rest = restAfterFirstWord( message );

        if ( appId == null )
        {
          if ( "HELLO".equals( keyword ) && !firstWord( rest ).isEmpty() )
          {
            appId = firstWord( rest );
            send( "WELCOME " + RelayClient.PROTOCOL_VERSION );
          }
          else
            send( "ERR no-hello say HELLO <app> <version> first" );
          continue;
        }

        switch ( keyword )
        {
          case "OPEN":   handleOpen( rest );  break;
          case "JOIN":   handleJoin( rest );  break;
          case "SAY":    handleSay( rest );   break;
          case "LEAVE":  leaveRoom();         break;
          case "FETCH":  handleFetch( rest ); break;
          default:
            send( "ERR unknown-command " + keyword );
            break;
        }
      }
    }

    private void handleOpen( String roomCode ) throws IOException
    {
      String code = firstWord( roomCode ).toUpperCase( Locale.ROOT );
      if ( code.isEmpty() )
      {
        send( "ERR bad-room a room code is required" );
        return;
      }

      String key = appId + "/" + code;
      synchronized ( rooms )
      {
        if ( rooms.containsKey( key ) )
        {
          send( "ERR room-taken that code is already in use" );
          return;
        }
        room = new Room( key, this );
        rooms.put( key, room );
      }
      send( "OPENED " + code );
    }

    private void handleJoin( String roomCode ) throws IOException
    {
      String code = firstWord( roomCode ).toUpperCase( Locale.ROOT );
      String key = appId + "/" + code;

      ClientHandler host;
      synchronized ( rooms )
      {
        Room candidate = rooms.get( key );
        if ( candidate == null )
        {
          send( "ERR no-such-room no game is waiting on that code" );
          return;
        }
        if ( candidate.guest != null )
        {
          send( "ERR room-full that game already has two players" );
          return;
        }
        candidate.guest = this;
        room = candidate;
        host = candidate.host;
      }

      host.send( "PAIRED" );
      send( "PAIRED" );
    }

    private void handleSay( String line ) throws IOException
    {
      ClientHandler peer = peerInRoom();
      if ( peer == null )
      {
        send( "ERR not-paired no peer to talk to" );
        return;
      }
      peer.send( "PEER " + line );
    }

    /**
     * The other occupant of this client's room, or null.
     */
    private ClientHandler peerInRoom()
    {
      Room current = room;
      if ( current == null )
        return null;
      synchronized ( rooms )
      {
        if ( current.host == this )
          return current.guest;
        if ( current.guest == this )
          return current.host;
      }
      return null;
    }

    /**
     * Leaves (and dissolves) the current room, telling the peer.
     */
    private void leaveRoom()
    {
      ClientHandler peer = peerInRoom();
      Room current = room;
      room = null;

      if ( current != null )
        synchronized ( rooms )
        {
          rooms.remove( current.key );
        }

      if ( peer != null )
      {
        peer.room = null;
        try
        {
          peer.send( "PEERLEFT" );
        }
        catch ( IOException ex )
        {
          // the peer is going away too; nothing to do
        }
      }
    }

    /**
     * Runs one proxied fetch on its own worker so slow origins never
     * stall this client's message loop.
     */
    private void handleFetch( String rest )
    {
      final String requestId = firstWord( rest );
      final String url = restAfterFirstWord( rest ).trim();

      Thread worker = new Thread( () -> performFetch( requestId, url ),
                                  "relay-fetch-" + requestId );
      worker.setDaemon( true );
      worker.start();
    }

    private void performFetch( String requestId, String urlText )
    {
      try
      {
        URL url = new URL( urlText );
        int redirects = 0;

        while ( true )
        {
          validateFetchTarget( url );

          HttpURLConnection conn = (HttpURLConnection) url.openConnection();
          conn.setRequestMethod( "GET" );
          conn.setInstanceFollowRedirects( false ); // each hop re-validated
          conn.setConnectTimeout( FETCH_TIMEOUT_MS );
          conn.setReadTimeout( FETCH_TIMEOUT_MS );
          conn.setRequestProperty( "User-Agent", "JavalabRelay/1" );

          int status = conn.getResponseCode();

          if ( status >= 300 && status < 400 )
          {
            String location = conn.getHeaderField( "Location" );
            conn.disconnect();
            if ( location == null || ++redirects > FETCH_MAX_REDIRECTS )
              throw new IOException( "too many redirects" );
            url = new URL( url, location );
            continue;
          }

          String contentType = conn.getContentType();
          send( "FETCHHDR " + requestId + " " + status + " "
              + ( contentType == null ? "" : contentType ) );

          InputStream body = ( status >= 400 ) ? conn.getErrorStream()
                                               : conn.getInputStream();
          if ( body != null )
            streamBody( requestId, body );

          send( "FETCHEND " + requestId );
          conn.disconnect();
          return;
        }
      }
      catch ( IOException | RuntimeException ex )
      {
        try
        {
          send( "FETCHERR " + requestId + " " + ex.getMessage() );
        }
        catch ( IOException ignored )
        {
          // client is gone; nothing to report to
        }
      }
    }

    /**
     * The open-proxy guard rails: http(s) only, and -- unless explicitly
     * allowed for development -- no loopback, private, or link-local
     * destinations, so the relay cannot be aimed at its own host or LAN.
     */
    private void validateFetchTarget( URL url ) throws IOException
    {
      String protocol = url.getProtocol().toLowerCase( Locale.ROOT );
      if ( !"http".equals( protocol ) && !"https".equals( protocol ) )
        throw new IOException( "only http(s) may be fetched" );

      if ( allowPrivateFetch )
        return;

      InetAddress address = InetAddress.getByName( url.getHost() );
      if ( address.isLoopbackAddress() || address.isSiteLocalAddress()
        || address.isLinkLocalAddress() || address.isAnyLocalAddress() )
        throw new IOException( "private addresses may not be fetched" );
    }

    /**
     * Streams a body back in base64 chunks, bounded by the size cap.
     */
    private void streamBody( String requestId, InputStream body )
        throws IOException
    {
      byte[] buffer = new byte[FETCH_CHUNK_BYTES];
      int total = 0;
      int n;

      while ( ( n = body.read( buffer ) ) > 0 )
      {
        total += n;
        if ( total > FETCH_MAX_BYTES )
          throw new IOException( "body exceeds the relay size cap" );

        byte[] exact = new byte[n];
        System.arraycopy( buffer, 0, exact, 0, n );
        send( "FETCHDATA " + requestId + " "
            + Base64.getEncoder().encodeToString( exact ) );
      }
      body.close();
    }

    /**
     * Sends one text frame (server frames are unmasked, per the RFC).
     */
    private void send( String message ) throws IOException
    {
      synchronized ( this )
      {
        WebSocketFrames.writeText( out, message, false );
      }
    }

    private void closeQuietly()
    {
      try
      {
        socket.close();
      }
      catch ( IOException ex )
      {
        // best effort
      }
    }
  }

  /**
   * The first space-delimited word of a message (or all of it).
   */
  private static String firstWord( String message )
  {
    int space = message.indexOf( ' ' );
    return ( space < 0 ) ? message : message.substring( 0, space );
  }

  /**
   * Everything after the first word, or the empty string.
   */
  private static String restAfterFirstWord( String message )
  {
    int space = message.indexOf( ' ' );
    return ( space < 0 ) ? "" : message.substring( space + 1 );
  }
}
