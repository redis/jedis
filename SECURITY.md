# Security Policy

## Reporting a Vulnerability

If you believe you have found a security vulnerability, to ensure proper review and assessment, we kindly ask
vulnerability reports be submitted through the
[Redis Vulnerability Disclosure Program](https://redis.io/redis-responsible-vulnerability-disclosure/).
Alternatively reach out via email to security@redis.com.

Please do **not** report security vulnerabilities through public GitHub issues.

## Trust Model

Jedis assumes a conformant Redis server selected and trusted by the application, over a
transport that protects against unauthorized response injection. On untrusted networks, use
TLS with certificate-chain and hostname verification.

Protection against a hostile, compromised or impersonated server is outside this trust model,
as is rejecting protocol input that a conformant server never emits. Reports requiring control
of the server or its reply stream are handled as ordinary bug reports or hardening proposals,
weighed against complexity and hot-path cost like any other change.
