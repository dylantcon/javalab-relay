package javalabrelay;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * One application's session with the javalab relay. The relay offers two
 * services, multiplexed over a single WebSocket and namespaced by the
 * application id given at HELLO:
 * <ul>
 *   <li><b>pair</b> -- rooms: one client OPENs a room code, another JOINs
 *       it, and from PAIRED onward the relay forwards opaque lines between
 *       them verbatim. The relay never understands the application's own
 *       protocol; it is a wire, not a referee. This carries game
 *       multiplayer.</li>
 *   <li><b>fetch</b> -- proxied HTTP GET: the relay fetches a URL on the
 *       client's behalf and streams the body back in base64 chunks. This
 *       exists because a CheerpJ page may only fetch same-origin
 *       resources; the relay widens the world for apps like
 *       SiteSelector.</li>
 * </ul>
 * The full wire grammar lives in PROTOCOL.md beside this source, which is
 * also the specification a relay server must implement.
 *
 * @author dylan
 */
public final class RelayClient implements RelayTransport.Listener
{
  /**
   * The protocol version spoken at HELLO.
   */
  public static final int PROTOCOL_VERSION = 1;

  /**
   * How long connect() waits for the relay's WELCOME.
   */
  private static final int WELCOME_TIMEOUT_MS = 10_000;

  /**
   * The alphabet room codes are drawn from: unambiguous uppercase --
   * no O/0 or I/1 confusion when read over a shoulder.
   */
  private static final String CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

  /**
   * The length of generated room codes.
   */
  private static final int CODE_LENGTH = 5;

  private static final SecureRandom RANDOM = new SecureRandom();

  /**
   * Receives pairing-service events.
   */
  public interface PairListener
  {
    /**
     * The room exists and awaits the second player.
     *
     * @param room the room code
     */
    void onWaiting( String room );

    /**
     * Both players are present; lines now flow.
     */
    void onPaired();

    /**
     * One line arrived from the peer, verbatim.
     *
     * @param line the peer's line
     */
    void onPeerLine( String line );

    /**
     * The peer left or lost its connection; the room is gone.
     */
    void onPeerLeft();

    /**
     * The relay refused a pairing request.
     *
     * @param code   the machine-readable error code
     * @param detail the human-readable explanation
     */
    void onError( String code, String detail );
  }

  /**
   * Receives the outcome of one proxied fetch.
   */
  public interface FetchListener
  {
    /**
     * The fetch completed.
     *
     * @param status      the HTTP status code
     * @param contentType the Content-Type header (may be empty)
     * @param body        the body bytes
     */
    void onFetched( int status, String contentType, byte[] body );

    /**
     * The fetch failed before or during transfer.
     *
     * @param reason the human-readable cause
     */
    void onFetchFailed( String reason );
  }

  /**
   * One fetch in flight: its listener and the body assembled so far.
   */
  private static final class PendingFetch
  {
    final FetchListener listener;
    final ByteArrayOutputStream body = new ByteArrayOutputStream();
    int status;
    String contentType = "";

    PendingFetch( FetchListener listener )
    {
      this.listener = listener;
    }
  }

  private final RelayTransport transport;
  private final String appId;

  private final CountDownLatch welcomed = new CountDownLatch( 1 );
  private final Map<Integer, PendingFetch> pendingFetches = new HashMap<>();
  private int nextFetchId = 1;

  private PairListener pairListener;
  private volatile boolean closed = false;

  /**
   * Binds a client to a transport for one application.
   *
   * @param transport the (not yet connected) transport
   * @param appId     this application's id, e.g. "seas-of-yore"
   */
  public RelayClient( RelayTransport transport, String appId )
  {
    this.transport = transport;
    this.appId = appId;
    transport.setListener( this );
  }

  /**
   * Connects the transport and completes the HELLO/WELCOME exchange.
   * Call off the EDT; it blocks briefly.
   *
   * @throws IOException if the relay is unreachable or unwelcoming
   */
  public void connect() throws IOException
  {
    transport.connect();
    transport.sendText( "HELLO " + appId + " " + PROTOCOL_VERSION );

    try
    {
      if ( !welcomed.await( WELCOME_TIMEOUT_MS, TimeUnit.MILLISECONDS ) )
        throw new IOException( "relay never said WELCOME" );
    }
    catch ( InterruptedException ex )
    {
      Thread.currentThread().interrupt();
      throw new IOException( "interrupted awaiting WELCOME" );
    }
  }

  /**
   * Opens a room and waits for an opponent to join it.
   *
   * @param room     the room code (use {@link #randomRoomCode()})
   * @param listener the pairing event consumer
   * @throws IOException if the transport fails
   */
  public void openRoom( String room, PairListener listener ) throws IOException
  {
    this.pairListener = listener;
    transport.sendText( "OPEN " + room );
  }

  /**
   * Joins an already-open room.
   *
   * @param room     the room code the host shared
   * @param listener the pairing event consumer
   * @throws IOException if the transport fails
   */
  public void joinRoom( String room, PairListener listener ) throws IOException
  {
    this.pairListener = listener;
    transport.sendText( "JOIN " + room );
  }

  /**
   * Sends one opaque line to the paired peer.
   *
   * @param line the application-protocol line
   * @throws IOException if the transport fails
   */
  public void sendToPeer( String line ) throws IOException
  {
    transport.sendText( "SAY " + line );
  }

  /**
   * Leaves the current room (the peer sees PEERLEFT).
   *
   * @throws IOException if the transport fails
   */
  public void leaveRoom() throws IOException
  {
    transport.sendText( "LEAVE" );
  }

  /**
   * Asks the relay to fetch a URL on this client's behalf.
   *
   * @param url      the http(s) URL to fetch
   * @param listener the outcome consumer
   * @throws IOException if the transport fails
   */
  public void fetch( String url, FetchListener listener ) throws IOException
  {
    int id;
    synchronized ( pendingFetches )
    {
      id = nextFetchId++;
      pendingFetches.put( id, new PendingFetch( listener ) );
    }
    transport.sendText( "FETCH " + id + " " + url );
  }

  /**
   * Closes the session and its transport.
   */
  public void close()
  {
    closed = true;
    transport.close();
  }

  /**
   * Generates a shoulder-readable room code.
   *
   * @return five characters from an unambiguous alphabet
   */
  public static String randomRoomCode()
  {
    StringBuilder code = new StringBuilder( CODE_LENGTH );
    for ( int i = 0; i < CODE_LENGTH; i++ )
      code.append( CODE_ALPHABET.charAt( RANDOM.nextInt( CODE_ALPHABET.length() ) ) );
    return code.toString();
  }

  // ------------------------------------------------------------------
  // Transport events (already on the application's dispatcher)
  // ------------------------------------------------------------------

  @Override
  public void onText( String message )
  {
    String keyword = firstWord( message );
    String rest = restAfterFirstWord( message );

    switch ( keyword )
    {
      case "WELCOME":
        welcomed.countDown();
        break;

      case "OPENED":
        if ( pairListener != null )
          pairListener.onWaiting( rest );
        break;

      case "PAIRED":
        if ( pairListener != null )
          pairListener.onPaired();
        break;

      case "PEER":
        if ( pairListener != null )
          pairListener.onPeerLine( rest );
        break;

      case "PEERLEFT":
        if ( pairListener != null )
          pairListener.onPeerLeft();
        break;

      case "ERR":
        if ( pairListener != null )
        {
          String code = firstWord( rest );
          pairListener.onError( code, restAfterFirstWord( rest ) );
        }
        break;

      case "FETCHHDR":
      case "FETCHDATA":
      case "FETCHEND":
      case "FETCHERR":
        handleFetchMessage( keyword, rest );
        break;

      default:
        // unknown server chatter: tolerated for forward compatibility
        break;
    }
  }

  @Override
  public void onClosed( String reason )
  {
    if ( closed )
      return;
    closed = true;

    if ( pairListener != null )
      pairListener.onPeerLeft();

    synchronized ( pendingFetches )
    {
      for ( PendingFetch pending : pendingFetches.values() )
        pending.listener.onFetchFailed( reason );
      pendingFetches.clear();
    }
  }

  /**
   * Routes one fetch-service message to its in-flight request.
   */
  private void handleFetchMessage( String keyword, String rest )
  {
    int requestId;
    try
    {
      requestId = Integer.parseInt( firstWord( rest ) );
    }
    catch ( NumberFormatException ex )
    {
      return; // malformed; nothing to route to
    }
    String payload = restAfterFirstWord( rest );

    PendingFetch pending;
    synchronized ( pendingFetches )
    {
      pending = pendingFetches.get( requestId );
    }
    if ( pending == null )
      return;

    switch ( keyword )
    {
      case "FETCHHDR":
        // payload: <status> <content-type...>
        pending.status = Integer.parseInt( firstWord( payload ) );
        pending.contentType = restAfterFirstWord( payload );
        break;

      case "FETCHDATA":
        byte[] chunk = Base64.getDecoder().decode( payload );
        pending.body.write( chunk, 0, chunk.length );
        break;

      case "FETCHEND":
        synchronized ( pendingFetches )
        {
          pendingFetches.remove( requestId );
        }
        pending.listener.onFetched( pending.status, pending.contentType,
                                    pending.body.toByteArray() );
        break;

      case "FETCHERR":
        synchronized ( pendingFetches )
        {
          pendingFetches.remove( requestId );
        }
        pending.listener.onFetchFailed( payload );
        break;

      default:
        break;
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
