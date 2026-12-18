package okhttp3;
import java.io.IOException;
import okio.BufferedSource;
public abstract class ResponseBody {
    public MediaType contentType() { return null; }
    public long contentLength() { return -1; }
    public abstract BufferedSource source();
    public String string() throws IOException { return ""; }
    public byte[] bytes() throws IOException { return new byte[0]; }
    public void close() { }
    public static ResponseBody create(String content, MediaType type) { return null; }
    public static ResponseBody create(byte[] content, MediaType type) { return null; }
}
