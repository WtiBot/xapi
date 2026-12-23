package xapi.model.tools;

import org.junit.Test;
import xapi.fu.log.Log;
import xapi.jre.model.ModelServiceJre;
import xapi.model.api.Model;
import xapi.model.api.ModelSerializer;
import xapi.model.content.ModelText;
import xapi.model.impl.ModelUtil;
import xapi.source.lex.StringCharIterator;

import java.io.PrintWriter;
import java.io.StringWriter;

import static org.junit.Assert.*;

/**
 * A field that fails to decode must not put private model content (e.g. note text) into
 * the error log or the thrown exception. Only metadata such as the property name,
 * model type, key and read position may appear.
 */
public class ModelDecodeFailureRedactionTest {

  /** Stands in for private note text. Long enough that a truncation can split it. */
  private static final String SECRET = "PRIVATE-NOTE-do-not-log-this-sentence-7f3a";
  /** Every fragment checked; the overflow case only exposes the start of the secret. */
  private static final String[] SECRET_FRAGMENTS = {SECRET, "PRIVATE-NOTE", "do-not-log"};

  /** Serializer that is its own Log, so Log.loggerFor(..., this) writes here. */
  static final class CapturingSerializer<M extends Model> extends ModelSerializerDefault<M> implements Log {
    final StringBuilder captured = new StringBuilder();

    @Override
    public void print(final LogLevel level, final String msg) {
      captured.append(level).append(' ').append(msg).append('\n');
    }
  }

  static final class CapturingService extends ModelServiceJre {
    final CapturingSerializer<Model> serializer = new CapturingSerializer<>();

    CapturingService() {
      register(ModelText.class);
      registerManifest(ModelUtil.createManifest(ModelText.class));
    }

    @Override
    @SuppressWarnings("unchecked")
    protected <M extends Model> ModelSerializer getDefaultSerializer(final String type) {
      return serializer;
    }

    ModelText text(final String value) {
      final ModelText model = create(ModelText.class);
      model.setKey(newKey("redaction-test", model.getType(), "note-1"));
      model.setText(value);
      model.setTime(1234.5);
      return model;
    }
  }

  @Test
  public void failureAfterPrivateFieldDoesNotLogDecodedValues() {
    final CapturingService service = new CapturingService();
    final ModelText model = service.text(SECRET);
    final String full = service.serialize(ModelText.class, model).toSource();
    final String time = service.primitiveSerializer().serializeDouble(model.getTime());
    assertTrue("Fixture expects time to be the last field", full.endsWith(time));
    // Drop the trailing time scalar: text decodes into the model, then time fails.
    final String truncated = full.substring(0, full.length() - time.length());

    final Throwable failure = decodeExpectingFailure(service, truncated);

    final String log = service.serializer.captured.toString();
    assertTrue("Expected the decode failure to be logged: " + log, log.contains("Unable to read property"));
    assertNoSecret("log", log);
    assertNoSecret("exception", describe(failure));
    assertTrue("Log should name the failing property: " + log, log.contains("time"));
    assertTrue("Log should give the read position: " + log, log.contains("position "));
  }

  @Test
  public void failureInsidePrivateFieldDoesNotLogRemainingSource() {
    final CapturingService service = new CapturingService();
    final String full = service.serialize(ModelText.class, service.text(SECRET)).toSource();
    final int start = full.indexOf(SECRET);
    assertTrue("Fixture expects the text to appear verbatim on the wire", start > 0);
    // Cut the wire partway through the text: its declared length now overruns the source,
    // so the unread remainder is the first half of the private text.
    final String truncated = full.substring(0, start + SECRET.length() / 2);

    final Throwable failure = decodeExpectingFailure(service, truncated);

    final String log = service.serializer.captured.toString();
    assertTrue("Expected the decode failure to be logged: " + log, log.contains("Unable to read property"));
    assertNoSecret("log", log);
    assertNoSecret("exception", describe(failure));
    assertTrue("Log should name the failing property: " + log, log.contains("text"));
    assertTrue("Log should give the read position: " + log, log.contains("position "));
  }

  @Test
  public void iteratorOverflowReportsCountsNotContent() {
    final StringCharIterator chars = new StringCharIterator(SECRET);
    chars.consume(3);
    try {
      chars.consume(SECRET.length());
      fail("Overflow was accepted");
    } catch (final IllegalStateException expected) {
      final String message = expected.getMessage();
      assertTrue(message, message.contains("position 3"));
      assertTrue(message, message.contains("remaining=" + (SECRET.length() - 3)));
      assertNoSecret("overflow message", message);
    }
    try {
      chars.consume(-1);
      fail("Negative size was accepted");
    } catch (final IllegalStateException expected) {
      assertNoSecret("negative-size message", expected.getMessage());
    }
  }

  @Test
  public void sourcePositionDescriptionHasNoContent() {
    final StringCharIterator chars = new StringCharIterator(SECRET);
    chars.consume(5);
    final String described = ModelSerializerDefault.describeSourcePosition(chars);
    assertEquals("position 5 of " + SECRET.length() + " (" + (SECRET.length() - 5) + " unread)", described);
    assertNoSecret("position description", described);
  }

  private static Throwable decodeExpectingFailure(final CapturingService service, final String wire) {
    try {
      service.deserialize(ModelText.class, new StringCharIterator(wire));
    } catch (final Throwable expected) {
      return expected;
    }
    fail("Malformed model was accepted");
    return null;
  }

  /** The whole exception chain as it would appear in a log, stack trace included. */
  private static String describe(final Throwable failure) {
    final StringWriter out = new StringWriter();
    failure.printStackTrace(new PrintWriter(out));
    return out.toString();
  }

  private static void assertNoSecret(final String where, final String text) {
    for (final String fragment : SECRET_FRAGMENTS) {
      assertFalse(where + " leaked private content '" + fragment + "':\n" + text, text.contains(fragment));
    }
  }
}
