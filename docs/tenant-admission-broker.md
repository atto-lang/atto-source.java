# Local tenant admission broker

The package-private TenantBrokerSession owns one started OresVM. The trusted host supplies a pinned Ed25519 public key, an independently measured binding and a maximum lifetime in nanoseconds. The caller owns the VM if open throws. On success, close the session to revoke and call awaitDrain outside scheduler threads. A timeout or failed drain requires quarantine. Never infer retirement from a revoked lease alone.

## Wire contract

Use one Unix-domain stream per admission in a host-controlled directory. Require OS access control and independent client authorization. The signature authenticates the response. It provides no request confidentiality or client authentication.

The request begins with a big-endian four-byte length. Reject lengths outside 1 through 16384 before allocation. The bytes after this prefix are the exact signed challenge.

1. ASCII atto.tenant-execution-grant.v1 followed by one zero byte.
2. 32 random nonce bytes.
3. Tenant and trust domain strings.
4. Incarnation and policy revision.
5. Policy and executable SHA-256 digest strings in lowercase hexadecimal.
6. Hardware epoch, topology string and requested lifetime in nanoseconds.

Strings use a four-byte big-endian byte count and strict UTF-8. Other integers are positive signed 64-bit big-endian values. Reject malformed, missing, unknown and trailing fields. Verify the caller, active tenant incarnation, current policy, placement, artifact and requested lifetime against independent authority records. Deny excessive lifetimes. Establish the revocation watch before responding. Signing arbitrary caller-supplied challenges is prohibited.

On success send only the 64-byte Ed25519 signature over the challenge. Close on denial. Keep the connection open while authorized. Send a byte or disconnect to withdraw the grant, including on loss of authority freshness. No refresh is permitted on this stream. The local deadline includes admission latency. A silent peer failure can remain undetected until expiry.

## Scope

The client does not run a policy issuer, provision socket permissions, measure hardware, qualify artifacts or isolate processes. Test signers use ephemeral keys and synthetic inputs only. Deployment must use a trusted host adapter. Do not expose session construction to guests.
