package okhttp3;
public final class Response {
    public Request request() { return new Request(); }
    public Protocol protocol() { return Protocol.HTTP_1_1; }
    public int code() { return 200; }
    public String message() { return ""; }
    public boolean isSuccessful() { return true; }
    public String header(String name) { return null; }
    public ResponseBody body() { return null; }
    public ResponseBody peekBody(long byteCount) { return null; }
    public Builder newBuilder() { return new Builder(); }
    public void close() { }
    public static class Builder {
        public Builder request(Request request) { return this; }
        public Builder protocol(Protocol protocol) { return this; }
        public Builder code(int code) { return this; }
        public Builder message(String message) { return this; }
        public Builder header(String name, String value) { return this; }
        public Builder addHeader(String name, String value) { return this; }
        public Builder removeHeader(String name) { return this; }
        public Builder body(ResponseBody body) { return this; }
        public Response build() { return new Response(); }
    }
}
