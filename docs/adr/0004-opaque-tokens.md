# 0004: Opaque bearer tokens
Status: accepted.
Spring Security opaque-token introspection against a table of token hashes: logout and suspension take effect
immediately. No cookies, so CSRF protection is disabled and CORS is not opened. The processor webhook is authenticated by HMAC instead.
