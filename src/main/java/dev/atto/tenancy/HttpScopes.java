package dev.atto.tenancy;

/**
 * Which web servers may be called. Each is null for none, or a list as in
 * {@code "example.com,*.example.org:443,[2001:db8::1]:80"}. Deny wins over allow. {@code "*"} and names reach only public
 * addresses: one of this machine or of a private network has to be allowed by address as well, or as {@code "localhost"},
 * in every scope of the grant.
 */
public record HttpScopes(String allow, String deny) {
    public static final HttpScopes NOTHING = new HttpScopes(null, null);

    public static HttpScopes allow(String servers) {
        return new HttpScopes(servers, null);
    }
    public HttpScopes withDeny(String servers) {
        return new HttpScopes(allow, servers);
    }
}
