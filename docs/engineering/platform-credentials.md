# Platform credentials

## Startup and rollout

Use `stirling.platform.auth.require-persistent=true` for a hosted deployment. Supply a Spring `DataSource` shared by all replicas and set `STIRLING_PLATFORM_HMAC_SECRET` from a secret manager to the same high-entropy random value on each replica. Use at least 32 random bytes before encoding. The property can also be passed as a JVM system property. With persistence required, startup fails if either input is missing.

The Spring-managed `PlatformTokenCodec` applies the two idempotent scripts in `app/core/src/main/resources/db/migration/` in order. `V43_00__create_platform_api_keys.sql` owns the hashed key registry. `V43_00_1__create_platform_session_revocations.sql` adds the tenant and token ID revocation table. Spring JDBC executes the SQL and probes the expected columns at startup. This application does not install Flyway. Later feature migrations need their own installation and upgrade tests.

Before the first rollout, back up the database, apply both scripts with the migration role, and boot a single instance to verify DDL and DML permissions. Run all JVMs and database sessions in UTC. Verify the same issued credential across replicas, revoke it on one, then confirm rejection on the other. A registry lookup error must interrupt the request. Investigate database availability before restoring traffic.

A standalone core install can start without a database. Its API keys and revocations stay local to that process. Without a configured secret its tokens expire on restart. Keep these settings out of hosted and multi-instance deployments.

## Issuance and termination

Only a trusted server component that has verified the account, tenant membership and current roles may call these methods. Never pass caller-supplied roles or tenant headers to the issuer.

- Use `issueBearerToken` for short-lived access. When used as the `stirling_session` cookie, require HTTPS, Secure, HttpOnly, an appropriate SameSite policy and CSRF checks on writes. Pass the verified tenant and original token to `revokeBearerToken` at logout. The same revocation covers both transports. Expired entries are pruned on subsequent revocations.
- Generate a random service credential of at least 32 bytes, deliver it once through a protected channel, then call `registerApiKey` with an expiry. Only a digest is persisted. Rotate by registering a distinct key, switching clients and calling `revokeApiKey` with the old value. Keep credentials out of logs and URLs.
- Membership removal and role changes must end outstanding sessions in the identity service. The guard checks the signed role snapshot until expiry or revocation. The platform library exposes no public credential-minting endpoint.

Rotate the signing secret as a coordinated cutover. Drain old replicas first because mixed keys invalidate requests intermittently. To roll back, keep both tables and stop platform traffic until every instance enforces the same revocation policy. Invalidate prior signed sessions before reverting to software that cannot read revocations. Restore a backup only after reconciling any revocations made after it was taken.

## Reproduction

Run `STIRLING_FLAVOR=core ./gradlew :stirling-pdf:test --tests 'stirling.software.SPDF.platform.auth.*' --rerun-tasks` for the embedded H2 variant. For the PostgreSQL variant, supply `PLATFORM_TEST_POSTGRES_URL` (a JDBC URL), `PLATFORM_TEST_POSTGRES_USER` and `PLATFORM_TEST_POSTGRES_PASSWORD` for a disposable empty instance. Run the same command. The verification workflow starts its own temporary PostgreSQL cluster and also runs the dedicated H2 lifecycle test. Use the historical upgrade workflow separately to verify licensed releases.
