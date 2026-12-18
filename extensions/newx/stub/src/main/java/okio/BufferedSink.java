package okio;
import java.io.IOException;
public interface BufferedSink {
    BufferedSink write(byte[] source) throws IOException;
    BufferedSink writeUtf8(String string) throws IOException;
}
