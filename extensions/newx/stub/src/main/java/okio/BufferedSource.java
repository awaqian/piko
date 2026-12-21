package okio;
import java.io.IOException;
public interface BufferedSource extends Source {
    String readUtf8() throws IOException;
    byte[] readByteArray() throws IOException;
    BufferedSource peek();
    boolean request(long byteCount) throws IOException;
    okio.Buffer buffer();
}
