package okhttp3;
public final class HttpUrl {
    public String host() { return ""; }
    public String scheme() { return "https"; }
    public String encodedPath() { return "/"; }
    public String encodedQuery() { return null; }
    public String queryParameter(String name) { return null; }
    public HttpUrl resolve(String link) { return null; }
    public Builder newBuilder() { return new Builder(); }
    public static HttpUrl parse(String url) { return null; }
    public static final class Builder {
        public Builder scheme(String scheme) { return this; }
        public Builder host(String host) { return this; }
        public Builder encodedPath(String encodedPath) { return this; }
        public Builder encodedQuery(String encodedQuery) { return this; }
        public Builder query(String query) { return this; }
        public Builder removeAllQueryParameters(String name) { return this; }
        public Builder addQueryParameter(String name, String value) { return this; }
        public Builder setQueryParameter(String name, String value) { return this; }
        public HttpUrl build() { return new HttpUrl(); }
    }
}
