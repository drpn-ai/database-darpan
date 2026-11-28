package darpan.database

/** Server-side JDBC URL/property builder — the single home for all dialect knowledge. Raw URLs are
 * never accepted from users because URL parameters can enable dangerous driver features
 * (allowLoadLocalInfile, autoDeserialize, ...). */
import darpan.facade.common.OutboundHttpPolicy

import java.net.InetAddress
import java.net.UnknownHostException
import java.util.function.Function

class JdbcUrlSupport {
    private static final def HOST_PATTERN = ~/^[A-Za-z0-9]([A-Za-z0-9._-]*[A-Za-z0-9])?$/
    private static final def DB_PATTERN = ~/^[A-Za-z0-9_$-]+$/
    private static final Map<String, Map> DIALECTS = [
            MYSQL   : [prefix: "jdbc:mysql://", defaultPort: 3306L],
            POSTGRES: [prefix: "jdbc:postgresql://", defaultPort: 5432L],
            DB2     : [prefix: "jdbc:db2://", defaultPort: 50000L],
    ]

    /** The dialect's default port (3306 / 5432 / 50000). */
    static long defaultPort(String dialect) { return DIALECTS[requireDialect(dialect)].defaultPort as long }

    static String dialectOf(Map config) {
        String d = (config.dialect ?: "MYSQL").toString().trim().toUpperCase()
        if (!DIALECTS.containsKey(d)) throw new IllegalArgumentException("Unsupported dialect '${d}' (supported: ${DIALECTS.keySet().join(', ')})")
        return d
    }

    /** Normalize + validate a bare dialect code. Fails CLOSED: an unknown/un-normalized dialect throws
     * rather than silently falling through to a permissive default. */
    private static String requireDialect(String dialect) {
        String d = dialect?.trim()?.toUpperCase()
        if (!d || !DIALECTS.containsKey(d)) throw new IllegalArgumentException("Unsupported dialect '${dialect}' (supported: ${DIALECTS.keySet().join(', ')})")
        return d
    }

    /**
     * The host's addresses, resolved once by lookup, when every one is routable; else IllegalArgumentException. Without
     * this a tenant-supplied host turns the Darpan server into an internal port scanner (connect latency and error text
     * reveal what is listening). The address rules are OutboundHttpPolicy's (OC201): RFC1918, IPv6 unique-local, CGNAT,
     * 0/8, 240/4, IPv4-in-IPv6, metadata, loopback, link-local. Fails CLOSED on an unresolvable host. A connection goes to
     * the returned address (VettedConnection), never to a second lookup. Empty when private hosts are allowed.
     */
    static List<InetAddress> assertHostAllowed(String host, boolean allowPrivateHosts, Function<String, InetAddress[]> lookup = VettedConnection.DNS) {
        if (allowPrivateHosts) return []
        try {
            return OutboundHttpPolicy.resolveVetted(host, lookup)
        } catch (UnknownHostException e) {
            if (e.message?.endsWith("did not resolve.")) throw new IllegalArgumentException("Cannot resolve host '${host}'.".toString())
            throw new IllegalArgumentException("Host '${host}' is non-routable or internal and cannot be used as a database source (${e.message}).".toString())
        }
    }

    /**
     * The deployment's private-host policy, in ONE place. Callers used to each re-read this property,
     * which meant a caller that forgot silently got the wrong default - and the env-gated integration
     * tests, which deliberately target loopback containers, called buildUrl(config) and were rejected.
     */
    static boolean privateHostsAllowed() {
        return "true".equalsIgnoreCase(System.getProperty("database_source_allow_private_hosts") ?: "false")
    }

    static String buildUrl(Map config, boolean allowPrivateHosts = privateHostsAllowed()) {
        Map d = DIALECTS[dialectOf(config)]
        String host = requireMatch(config.host?.toString()?.trim(), HOST_PATTERN, "host")
        String db = requireMatch(config.databaseName?.toString()?.trim(), DB_PATTERN, "databaseName")
        long port = (config.port ?: d.defaultPort) as long
        if (port < 1 || port > 65535) throw new IllegalArgumentException("port out of range: ${port}")
        // DNS resolution is deliberately LAST: every cheap syntactic check runs first, so a malformed
        // databaseName or port fails for its own reason instead of being masked by a lookup failure.
        assertHostAllowed(host, allowPrivateHosts)
        return "${d.prefix}${host}:${port}/${db}"
    }

    static Properties connectionProperties(Map config) {
        String dialect = dialectOf(config)
        boolean tls = "Y".equalsIgnoreCase(config.requireTls?.toString() ?: "Y")
        long connectSeconds = (config.connectTimeoutSeconds ?: 10L) as long
        long socketSeconds = (config.queryTimeoutSeconds ?: 300L) as long
        Map<String, String> trust = tls ? TlsTrustSupport.trustFiles(config.caCertPem?.toString()) : null
        Properties p = new Properties()
        p.setProperty("user", config.username?.toString() ?: "")
        p.setProperty("password", config.password?.toString() ?: "")
        switch (dialect) {
            case "MYSQL":
                p.setProperty("allowLoadLocalInfile", "false")
                p.setProperty("allowUrlInLocalInfile", "false")
                p.setProperty("allowMultiQueries", "false")
                p.setProperty("useCursorFetch", "true")
                // DAR-BE-082: TLS required means the server proves who it is (CA chain and hostname), not only encryption.
                p.setProperty("sslMode", tls ? "VERIFY_IDENTITY" : "PREFERRED")
                if (tls) {
                    p.setProperty("trustCertificateKeyStoreUrl", "file:" + trust.p12Path)
                    p.setProperty("trustCertificateKeyStoreType", "PKCS12")
                    p.setProperty("trustCertificateKeyStorePassword", trust.p12Password)
                }
                p.setProperty("connectTimeout", String.valueOf(connectSeconds * 1000L))   // Connector/J: ms
                p.setProperty("socketTimeout", String.valueOf(socketSeconds * 1000L))
                break
            case "POSTGRES":
                p.setProperty("sslmode", tls ? "verify-full" : "prefer")
                if (tls) p.setProperty("sslrootcert", trust.pemPath)
                p.setProperty("connectTimeout", String.valueOf(connectSeconds))           // pgjdbc: seconds
                p.setProperty("socketTimeout", String.valueOf(socketSeconds))
                p.setProperty("readOnlyMode", "always")   // pgjdbc-side read-only enforcement
                break
            case "DB2":
                p.setProperty("sslConnection", tls ? "true" : "false")
                if (tls) {
                    p.setProperty("sslCertLocation", trust.pemPath)
                    p.setProperty("sslHostnameValidation", "BASIC")
                }
                p.setProperty("loginTimeout", String.valueOf(connectSeconds))             // jcc: seconds
                // OC230: no automatic client reroute. The server names alternate servers in its connect reply and JCC
                // connects to them on a communication failure, unvetted: a hostile Db2 could send Darpan to an internal
                // host (TLS does not stop it; the tenant supplies the CA). maxRetriesForClientReroute is JCC's retry
                // count (-1 = its default); 0 retries none. The other switches are DB2BaseDataSource.NO (2).
                p.setProperty("maxRetriesForClientReroute", "0")
                p.setProperty("retryIntervalForClientReroute", "0")
                p.setProperty("enableClientAffinitiesList", "2")
                p.setProperty("enableSeamlessFailover", "2")
                p.setProperty("enableAlternateServerListFirstConnect", "2")
                p.setProperty("enableSysplexWLB", "false")
                break
        }
        return p
    }

    /** Session-level read-only statements executed right after connect (first fence; the second is the
     * documented SELECT-only grant). Db2 LUW has no session-level statement — grant + setReadOnly only. */
    static List<String> readOnlySessionStatements(String dialect) {
        switch (requireDialect(dialect)) {
            case "MYSQL": return ["SET SESSION TRANSACTION READ ONLY"]
            case "POSTGRES": return ["SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY"]
            default: return []   // DB2 LUW: known dialect, no session-level statement — [] is a VALID result
        }
    }

    static String testQuery(String dialect) {
        return requireDialect(dialect) == "DB2" ? "SELECT 1 FROM SYSIBM.SYSDUMMY1" : "SELECT 1"
    }

    private static String requireMatch(String value, def pattern, String label) {
        if (!value || !(value ==~ pattern)) throw new IllegalArgumentException("Invalid ${label}: '${value}'")
        return value
    }
}
