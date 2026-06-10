package javalabrelay;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * The RFC 6455 wire format, shared by the client transport and the
 * reference server so both sides are exercised by the same tested code.
 * Only what the relay needs is implemented: text, close, ping and pong
 * frames, client-side masking, and receive-side defragmentation. Binary
 * frames and extensions are out of scope.
 *
 * <p>A WebSocket frame is a small header -- FIN flag and opcode in the
 * first byte, mask flag and a 7/16/64-bit payload length in the rest --
 * followed by the payload, XOR-masked with a random 4-byte key when sent
 * by a client (the masking exists to defeat misbehaving HTTP proxies, not
 * for secrecy).</p>
 *
 * @author dylan
 */
final class WebSocketFrames
{
  /** Continuation of a fragmented message. */
  static final int OP_CONTINUATION = 0x0;
  /** A UTF-8 text message. */
  static final int OP_TEXT = 0x1;
  /** Connection close. */
  static final int OP_CLOSE = 0x8;
  /** Keep-alive probe; must be answered with a pong. */
  static final int OP_PING = 0x9;
  /** Keep-alive answer. */
  static final int OP_PONG = 0xA;

  /**
   * The protocol GUID every WebSocket handshake mixes into its accept key,
   * fixed by RFC 6455.
   */
  static final String HANDSHAKE_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

  /**
   * A hard ceiling on accepted payload size, so a misbehaving peer cannot
   * balloon memory. Generous for a line-oriented protocol.
   */
  static final int MAX_PAYLOAD = 1 << 20; // 1 MiB

  /**
   * Shared randomness for client masking keys.
   */
  private static final SecureRandom RANDOM = new SecureRandom();

  /**
   * Not instantiable; a codec, not an object.
   */
  private WebSocketFrames() {}

  /**
   * One decoded frame.
   */
  static final class Frame
  {
    /** The opcode (OP_* constant). */
    final int opcode;
    /** Whether this frame finishes its message. */
    final boolean fin;
    /** The unmasked payload bytes. */
    final byte[] payload;

    Frame( int opcode, boolean fin, byte[] payload )
    {
      this.opcode = opcode;
      this.fin = fin;
      this.payload = payload;
    }
  }

  /**
   * Writes one unfragmented frame.
   *
   * @param out     the stream to write to
   * @param opcode  the frame opcode
   * @param payload the payload bytes (may be empty)
   * @param mask    true to mask (clients must; servers must not)
   * @throws IOException if the stream fails
   */
  static void writeFrame( OutputStream out, int opcode, byte[] payload,
                          boolean mask ) throws IOException
  {
    out.write( 0x80 | ( opcode & 0x0F ) ); // FIN set: we never fragment sends

    int maskBit = mask ? 0x80 : 0x00;
    if ( payload.length < 126 )
    {
      out.write( maskBit | payload.length );
    }
    else if ( payload.length <= 0xFFFF )
    {
      out.write( maskBit | 126 );
      out.write( ( payload.length >>> 8 ) & 0xFF );
      out.write( payload.length & 0xFF );
    }
    else
    {
      out.write( maskBit | 127 );
      long len = payload.length;
      for ( int shift = 56; shift >= 0; shift -= 8 )
        out.write( (int) ( ( len >>> shift ) & 0xFF ) );
    }

    if ( mask )
    {
      byte[] key = new byte[4];
      RANDOM.nextBytes( key );
      out.write( key );

      byte[] masked = new byte[payload.length];
      for ( int i = 0; i < payload.length; i++ )
        masked[i] = (byte) ( payload[i] ^ key[i & 3] );
      out.write( masked );
    }
    else
    {
      out.write( payload );
    }
    out.flush();
  }

  /**
   * Convenience for sending one text message.
   *
   * @param out  the stream to write to
   * @param text the message text
   * @param mask true to mask (client side)
   * @throws IOException if the stream fails
   */
  static void writeText( OutputStream out, String text, boolean mask )
      throws IOException
  {
    writeFrame( out, OP_TEXT, text.getBytes( StandardCharsets.UTF_8 ), mask );
  }

  /**
   * Reads one frame, unmasking if needed.
   *
   * @param in the stream to read from
   * @return the decoded frame
   * @throws IOException on stream failure, oversized payload, or EOF
   */
  static Frame readFrame( InputStream in ) throws IOException
  {
    int b0 = requireByte( in );
    boolean fin = ( b0 & 0x80 ) != 0;
    int opcode = b0 & 0x0F;

    int b1 = requireByte( in );
    boolean masked = ( b1 & 0x80 ) != 0;
    long length = b1 & 0x7F;

    if ( length == 126 )
      length = ( (long) requireByte( in ) << 8 ) | requireByte( in );
    else if ( length == 127 )
    {
      length = 0;
      for ( int i = 0; i < 8; i++ )
        length = ( length << 8 ) | requireByte( in );
    }

    if ( length < 0 || length > MAX_PAYLOAD )
      throw new IOException( "frame payload too large: " + length );

    byte[] key = null;
    if ( masked )
    {
      key = new byte[4];
      readFully( in, key );
    }

    byte[] payload = new byte[(int) length];
    readFully( in, payload );

    if ( masked )
      for ( int i = 0; i < payload.length; i++ )
        payload[i] = (byte) ( payload[i] ^ key[i & 3] );

    return new Frame( opcode, fin, payload );
  }

  /**
   * Reads frames until one whole text message is assembled, transparently
   * answering pings and surfacing closes.
   *
   * @param in  the stream to read from
   * @param out the stream pings are answered on
   * @param maskReplies whether pong replies must be masked (client side)
   * @return the message text, or null if the peer sent a close frame
   * @throws IOException if the stream fails
   */
  static String readText( InputStream in, OutputStream out, boolean maskReplies )
      throws IOException
  {
    StringBuilder assembled = null;

    while ( true )
    {
      Frame frame = readFrame( in );

      switch ( frame.opcode )
      {
        case OP_PING:
          writeFrame( out, OP_PONG, frame.payload, maskReplies );
          break;

        case OP_PONG:
          break; // unsolicited pongs are legal and ignorable

        case OP_CLOSE:
          return null;

        case OP_TEXT:
        case OP_CONTINUATION:
          String piece = new String( frame.payload, StandardCharsets.UTF_8 );
          if ( frame.fin && assembled == null )
            return piece;            // the common, unfragmented case
          if ( assembled == null )
            assembled = new StringBuilder();
          assembled.append( piece );
          if ( frame.fin )
            return assembled.toString();
          break;

        default:
          throw new IOException( "unsupported opcode: " + frame.opcode );
      }
    }
  }

  /**
   * Computes the Sec-WebSocket-Accept value for a handshake key, as both
   * sides of the handshake must.
   *
   * @param secWebSocketKey the client's Sec-WebSocket-Key header value
   * @return the base64 accept token
   */
  static String acceptKeyFor( String secWebSocketKey )
  {
    try
    {
      MessageDigest sha1 = MessageDigest.getInstance( "SHA-1" );
      byte[] digest = sha1.digest(
          ( secWebSocketKey + HANDSHAKE_GUID ).getBytes( StandardCharsets.US_ASCII ) );
      return Base64.getEncoder().encodeToString( digest );
    }
    catch ( NoSuchAlgorithmException ex )
    {
      throw new IllegalStateException( "JVM lacks SHA-1", ex ); // cannot happen
    }
  }

  /**
   * Generates a random client handshake key.
   *
   * @return 16 random bytes, base64 encoded
   */
  static String randomHandshakeKey()
  {
    byte[] nonce = new byte[16];
    RANDOM.nextBytes( nonce );
    return Base64.getEncoder().encodeToString( nonce );
  }

  /**
   * Reads one byte or dies trying.
   */
  private static int requireByte( InputStream in ) throws IOException
  {
    int b = in.read();
    if ( b < 0 )
      throw new EOFException( "connection ended mid-frame" );
    return b;
  }

  /**
   * Fills the buffer completely or throws.
   */
  private static void readFully( InputStream in, byte[] buffer ) throws IOException
  {
    int off = 0;
    while ( off < buffer.length )
    {
      int n = in.read( buffer, off, buffer.length - off );
      if ( n < 0 )
        throw new EOFException( "connection ended mid-frame" );
      off += n;
    }
  }
}
