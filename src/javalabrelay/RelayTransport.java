package javalabrelay;

import java.io.IOException;

/**
 * One full-duplex text-message pipe to the relay. The protocol above this
 * interface neither knows nor cares how the bytes move; that is the whole
 * point. Two implementations exist:
 * <ul>
 *   <li>{@link DesktopWebSocketTransport} -- a from-scratch RFC 6455
 *       WebSocket client over plain or TLS sockets, for ordinary JVMs;</li>
 *   <li>{@link BrowserWebSocketTransport} -- a shim over the browser's own
 *       WebSocket, for builds running under CheerpJ, where raw sockets do
 *       not exist.</li>
 * </ul>
 * One message corresponds to one WebSocket text frame.
 *
 * @author dylan
 */
public interface RelayTransport
{
  /**
   * Receives transport events on the {@link Dispatcher} the transport was
   * built with.
   */
  interface Listener
  {
    /**
     * One text message arrived from the relay.
     *
     * @param message the message text
     */
    void onText( String message );

    /**
     * The connection ended -- deliberately, by the peer, or by failure.
     * No further callbacks follow.
     *
     * @param reason a human-readable cause
     */
    void onClosed( String reason );
  }

  /**
   * Sets the event listener. Must be called before {@link #connect()}.
   *
   * @param listener the consumer of transport events
   */
  void setListener( Listener listener );

  /**
   * Opens the connection, blocking until the pipe is ready for traffic.
   *
   * @throws IOException if the relay cannot be reached
   */
  void connect() throws IOException;

  /**
   * Sends one text message.
   *
   * @param message the message text
   * @throws IOException if the pipe has failed
   */
  void sendText( String message ) throws IOException;

  /**
   * Closes the connection. Idempotent.
   */
  void close();
}
