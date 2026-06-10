package javalabrelay;

import java.io.IOException;
import java.net.URI;

/**
 * The CheerpJ transport: a shim over the browser's own WebSocket. A page
 * cannot open raw sockets, but CheerpJ lets Java {@code native} methods be
 * implemented in JavaScript -- so this class declares the four primitives
 * it needs and the page supplies them (see {@code docs/cheerpj-shim.js} in
 * this repository, which must be passed to {@code cheerpjInit} as part of
 * the page's natives).
 *
 * <p>Events flow Java-ward by polling: the JS side buffers incoming
 * messages and state changes per connection handle, and a daemon thread
 * here drains that buffer every few dozen milliseconds. For line-oriented,
 * turn-based traffic that latency is imperceptible, and polling avoids
 * the complexity of JS-to-Java callbacks entirely.</p>
 *
 * @author dylan
 */
public final class BrowserWebSocketTransport implements RelayTransport
{
  /**
   * How often the poll thread drains the JS-side event buffer.
   */
  private static final int POLL_INTERVAL_MS = 40;

  /**
   * How long connect() waits for the browser socket to open.
   */
  private static final int CONNECT_TIMEOUT_MS = 15_000;

  /** JS-side states, mirrored by the shim. */
  private static final int STATE_CONNECTING = 0;
  private static final int STATE_OPEN = 1;
  private static final int STATE_CLOSED = 2;

  // ------------------------------------------------------------------
  // The four primitives the page's JavaScript shim implements.
  // ------------------------------------------------------------------

  /**
   * Opens a browser WebSocket to the URI and returns its handle.
   */
  private static native int nativeOpen( String uri );

  /**
   * The connection's current state (STATE_* above).
   */
  private static native int nativeState( int handle );

  /**
   * Sends one text message on an open connection.
   */
  private static native void nativeSend( int handle, String text );

  /**
   * The oldest undelivered incoming text message, or null if none waits.
   */
  private static native String nativePollMessage( int handle );

  /**
   * Closes the connection and releases the handle.
   */
  private static native void nativeClose( int handle );

  private final URI uri;
  private final Dispatcher dispatcher;

  private Listener listener;
  private int handle = -1;
  private volatile boolean closed = false;

  /**
   * Prepares a transport for one relay URI. Nothing touches the network
   * until {@link #connect()}.
   *
   * @param uri        the ws:// or wss:// relay endpoint
   * @param dispatcher where listener callbacks are delivered
   */
  public BrowserWebSocketTransport( URI uri, Dispatcher dispatcher )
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
   * Opens the browser WebSocket and waits (politely, off the EDT) for it
   * to finish connecting, then starts the polling thread.
   *
   * @throws IOException if the browser socket fails or times out
   */
  @Override
  public void connect() throws IOException
  {
    handle = nativeOpen( uri.toString() );

    long deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS;
    while ( nativeState( handle ) == STATE_CONNECTING )
    {
      if ( System.currentTimeMillis() > deadline )
      {
        nativeClose( handle );
        throw new IOException( "relay connection timed out: " + uri );
      }
      sleepQuietly( POLL_INTERVAL_MS );
    }

    if ( nativeState( handle ) != STATE_OPEN )
      throw new IOException( "relay connection failed: " + uri );

    Thread poller = new Thread( this::pollLoop, "relay-browser-poller" );
    poller.setDaemon( true );
    poller.start();
  }

  /**
   * The polling thread: drains buffered messages and watches for closure.
   */
  private void pollLoop()
  {
    while ( !closed )
    {
      String message;
      while ( ( message = nativePollMessage( handle ) ) != null )
      {
        final String delivered = message;
        dispatcher.run( () -> listener.onText( delivered ) );
      }

      if ( nativeState( handle ) == STATE_CLOSED )
      {
        if ( !closed )
        {
          closed = true;
          dispatcher.run( () -> listener.onClosed( "connection closed" ) );
        }
        return;
      }

      sleepQuietly( POLL_INTERVAL_MS );
    }
  }

  @Override
  public void sendText( String message ) throws IOException
  {
    if ( closed || nativeState( handle ) != STATE_OPEN )
      throw new IOException( "transport is closed" );
    nativeSend( handle, message );
  }

  @Override
  public void close()
  {
    if ( closed )
      return;
    closed = true;
    nativeClose( handle );
  }

  /**
   * Sleeps without letting an interrupt break the loop's contract.
   */
  private static void sleepQuietly( int millis )
  {
    try
    {
      Thread.sleep( millis );
    }
    catch ( InterruptedException ex )
    {
      Thread.currentThread().interrupt();
    }
  }
}
