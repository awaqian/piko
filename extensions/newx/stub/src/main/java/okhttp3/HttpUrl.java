package okhttp3;

public final class HttpUrl {
    public String host() {
        return "";
    }

    public String encodedPath() {
        return "/";
    }

    public String encodedQuery() {
        return null;
    }

    public HttpUrl resolve(String link) {
        return null;
    }

    public static final class Builder {
        public Builder scheme(String scheme) {
            return this;
        }

        public Builder host(String host) {
            return this;
        }

        public Builder encodedPath(String encodedPath) {
            return this;
        }

        public Builder encodedQuery(String encodedQuery) {
            return this;
        }

        public HttpUrl build() {
            return new HttpUrl();
        }
    }
}
