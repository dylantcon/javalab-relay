package javalabrelay;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * The library's integration test: boots the reference server on an
 * ephemeral port, connects two genuine DesktopWebSocketTransport clients
 * to it over localhost, and walks the whole protocol -- handshake,
 * pairing, bidirectional passthrough, error cases, peer departure, and a
 * proxied fetch against a local HTTP server. Run it with
 * {@code java javalabrelay.SelfTest}; it prints PASS lines and exits
 * nonzero on the first failure.
 *
 * @author dylan
 */
public final class SelfTest
{
  /**
   * How long any single expected event may take to arrive.
   */
  private static final int WAIT_MS = 5_000;

  /**
   * Collects pairing events into pollable queues for assertions.
   */
  private static final class RecordingPairListener implements RelayClient.PairListener
  {
    final BlockingQueue<String> events = new ArrayBlockingQueue<>( 64 );

    @Override
    public void onWaiting( String room )
    {
      events.add( "WAITING " + room );
    }

    @Override
    public void onPaired()
    {
      events.add( "PAIRED" );
    }

    @Override
    public void onPeerLine( String line )
    {
      events.add( "LINE " + line );
    }

    @Override
    public void onPeerLeft()
    {
      events.add( "PEERLEFT" );
    }

    @Override
    public void onError( String code, String detail )
    {
      events.add( "ERR " + code );
    }
  }

  private SelfTest() {}

  /**
   * Runs the suite.
   *
   * @param args unused
   * @throws Exception on the first failed expectation
   */
  public static void main( String[] args ) throws Exception
  {
    // a relay on an ephemeral port, private fetches allowed (we fetch
    // from a localhost origin below)
    ReferenceRelayServer relay = new ReferenceRelayServer( 0, true );
    relay.runInBackground();
    URI relayUri = URI.create( "ws://127.0.0.1:" + relay.getPort() + "/relay" );

    // a tiny origin server for the fetch test
    HttpServer origin = HttpServer.create( new InetSocketAddress( 0 ), 0 );
    byte[] greeting = "hail from the origin".getBytes( StandardCharsets.UTF_8 );
    origin.createContext( "/hello", exchange ->
    {
      exchange.getResponseHeaders().add( "Content-Type", "text/plain" );
      exchange.sendResponseHeaders( 200, greeting.length );
      try ( OutputStream body = exchange.getResponseBody() )
      {
        body.write( greeting );
      }
    });
    origin.start();
    String originUrl = "http://127.0.0.1:" + origin.getAddress().getPort() + "/hello";

    // two clients, callbacks delivered directly (no EDT in a test)
    RelayClient host = new RelayClient(
        new DesktopWebSocketTransport( relayUri, Runnable::run ), "selftest" );
    RelayClient guest = new RelayClient(
        new DesktopWebSocketTransport( relayUri, Runnable::run ), "selftest" );

    host.connect();
    guest.connect();
    pass( "handshake: both clients connected and WELCOMEd" );

    // --- pairing -----------------------------------------------------
    RecordingPairListener hostEvents = new RecordingPairListener();
    RecordingPairListener guestEvents = new RecordingPairListener();

    String room = RelayClient.randomRoomCode();
    host.openRoom( room, hostEvents );
    expect( hostEvents.events, "WAITING " + room, "host told room is waiting" );

    // a wrong code must be refused
    guest.joinRoom( "ZZZZZ", guestEvents );
    expect( guestEvents.events, "ERR no-such-room", "bad room code refused" );

    guest.joinRoom( room, guestEvents );
    expect( guestEvents.events, "PAIRED", "guest paired" );
    expect( hostEvents.events, "PAIRED", "host paired" );

    // --- passthrough, both directions --------------------------------
    host.sendToPeer( "GSHOT 3 4" );
    expect( guestEvents.events, "LINE GSHOT 3 4", "host line reached guest verbatim" );

    guest.sendToPeer( "GRESULT 3 4 HIT" );
    expect( hostEvents.events, "LINE GRESULT 3 4 HIT", "guest line reached host verbatim" );

    // --- fetch service ------------------------------------------------
    BlockingQueue<String> fetched = new ArrayBlockingQueue<>( 4 );
    host.fetch( originUrl, new RelayClient.FetchListener()
    {
      @Override
      public void onFetched( int status, String contentType, byte[] body )
      {
        fetched.add( status + "|" + new String( body, StandardCharsets.UTF_8 ) );
      }

      @Override
      public void onFetchFailed( String reason )
      {
        fetched.add( "FAILED|" + reason );
      }
    });
    String outcome = fetched.poll( WAIT_MS, TimeUnit.MILLISECONDS );
    if ( !"200|hail from the origin".equals( outcome ) )
      fail( "fetch returned: " + outcome );
    pass( "fetch: proxied GET returned the origin body" );

    // --- departure -----------------------------------------------------
    guest.close();
    expect( hostEvents.events, "PEERLEFT", "host told the guest left" );

    host.close();
    origin.stop( 0 );
    relay.shutdown();

    System.out.println( "ALL TESTS PASSED" );
  }

  /**
   * Waits for the next event on a queue and asserts its value.
   */
  private static void expect( BlockingQueue<String> events, String wanted,
                              String description ) throws Exception
  {
    String got = events.poll( WAIT_MS, TimeUnit.MILLISECONDS );
    if ( !wanted.equals( got ) )
      fail( description + " -- wanted [" + wanted + "] got [" + got + "]" );
    pass( description );
  }

  private static void pass( String description )
  {
    System.out.println( "PASS: " + description );
  }

  private static void fail( String description ) throws IOException
  {
    System.out.println( "FAIL: " + description );
    System.exit( 1 );
  }
}
