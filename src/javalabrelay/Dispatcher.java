package javalabrelay;

/**
 * Where a transport delivers its callbacks. Swing applications pass
 * {@code SwingUtilities::invokeLater} so every event lands on the EDT;
 * headless tests pass {@code Runnable::run} for direct delivery.
 *
 * @author dylan
 */
public interface Dispatcher
{
  /**
   * Runs one delivery task on the consumer's chosen thread.
   *
   * @param task the callback delivery to run
   */
  void run( Runnable task );
}
