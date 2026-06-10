package javalabrelay;

import java.net.URI;

/**
 * Chooses the right {@link RelayTransport} for the runtime. Desktop JVMs
 * speak RFC 6455 themselves; CheerpJ builds borrow the browser's WebSocket
 * through the JavaScript shim. Applications signal the browser case by
 * setting the {@code javalab.browser} system property (conventionally from
 * a {@code --browser} command-line flag the page passes to main), so one
 * jar serves both worlds.
 *
 * @author dylan
 */
public final class RelayTransports
{
  /**
   * The system property that marks a CheerpJ (in-browser) run.
   */
  public static final String BROWSER_PROPERTY = "javalab.browser";

  /**
   * The system property overriding the default relay endpoint.
   */
  public static final String URI_PROPERTY = "javalab.relay.uri";

  /**
   * The default relay endpoint: the javalab host.
   */
  public static final String DEFAULT_URI = "wss://javalab.dconn.dev/relay";

  /**
   * Not instantiable; a factory.
   */
  private RelayTransports() {}

  /**
   * Whether this run has declared itself to be inside a browser.
   *
   * @return true if the javalab.browser property is set
   */
  public static boolean inBrowser()
  {
    return Boolean.getBoolean( BROWSER_PROPERTY );
  }

  /**
   * The relay endpoint to use: the override property if set, otherwise
   * the javalab default.
   *
   * @return the relay URI
   */
  public static URI relayUri()
  {
    return URI.create( System.getProperty( URI_PROPERTY, DEFAULT_URI ) );
  }

  /**
   * Builds (without connecting) the right transport for this runtime.
   *
   * @param uri        the relay endpoint
   * @param dispatcher where events should be delivered
   * @return a desktop or browser transport, per {@link #inBrowser()}
   */
  public static RelayTransport create( URI uri, Dispatcher dispatcher )
  {
    return inBrowser()
         ? new BrowserWebSocketTransport( uri, dispatcher )
         : new DesktopWebSocketTransport( uri, dispatcher );
  }
}
