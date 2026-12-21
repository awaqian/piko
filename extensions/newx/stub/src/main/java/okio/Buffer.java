package okio;
import java.io.IOException;
public class Buffer implements BufferedSink, BufferedSource {
    public Buffer write(byte[] source) throws IOException { return this; }
    public Buffer writeUtf8(String string) throws IOException { return this; }
    public String readUtf8() throws IOException { return ""; }
    public byte[] readByteArray() throws IOException { return new byte[0]; }
    public BufferedSource peek() { return this; }
    public boolean request(long byteCount) throws IOException { return true; }
    public Buffer buffer() { return this; }
    public Buffer clone() { return this; }
    public long size() { return 0; }
    public String readUtf8(long byteCount) throws IOException { return ""; }
    public long read(Buffer sink, long byteCount) throws IOException { return -1; }
    public Timeout timeout() { return new Timeout(); }
    public void close() throws IOException { }
}
