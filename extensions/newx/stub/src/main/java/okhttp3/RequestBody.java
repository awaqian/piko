package okhttp3;
import java.io.IOException;
import okio.BufferedSink;
public abstract class RequestBody {
    public MediaType contentType() { return null; }
    public long contentLength() throws IOException { return -1; }
    public abstract void writeTo(BufferedSink sink) throws IOException;
    public static RequestBody create(String content, MediaType type) { return null; }
    public static RequestBody create(byte[] content, MediaType type) { return null; }
}
