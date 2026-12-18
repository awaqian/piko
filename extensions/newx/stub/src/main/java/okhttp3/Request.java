package okhttp3;
public final class Request {
    public HttpUrl url() { return new HttpUrl(); }
    public String method() { return "GET"; }
    public RequestBody body() { return null; }
    public String header(String name) { return null; }
    public Builder newBuilder() { return new Builder(); }
    public static class Builder {
        public Builder url(HttpUrl url) { return this; }
        public Builder url(String url) { return this; }
        public Builder header(String name, String value) { return this; }
        public Builder addHeader(String name, String value) { return this; }
        public Builder removeHeader(String name) { return this; }
        public Builder method(String method, RequestBody body) { return this; }
        public Builder get() { return this; }
        public Builder post(RequestBody body) { return this; }
        public Request build() { return new Request(); }
    }
}
