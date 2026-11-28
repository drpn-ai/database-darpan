package darpan.database

import org.junit.jupiter.api.Test
import static org.junit.jupiter.api.Assertions.*

class JdbcUrlSupportTests {
    private static Map base(String dialect = "MYSQL") {
        [dialect: dialect, host: "db.example.internal", databaseName: "orders",
         username: "darpan_ro", password: "pw", requireTls: "Y",
         connectTimeoutSeconds: 10L, queryTimeoutSeconds: 300L]
    }

    @Test void buildsCanonicalUrlsPerDialect() {
        assertEquals("jdbc:mysql://db.example.internal:3306/orders", JdbcUrlSupport.buildUrl(base("MYSQL"), true))
        assertEquals("jdbc:postgresql://db.example.internal:5432/orders", JdbcUrlSupport.buildUrl(base("POSTGRES"), true))
        assertEquals("jdbc:db2://db.example.internal:50000/orders", JdbcUrlSupport.buildUrl(base("DB2"), true))
        assertEquals("jdbc:mysql://db.example.internal:3306/orders", JdbcUrlSupport.buildUrl(base(null), true))   // null dialect defaults to MYSQL
    }
    @Test void explicitPortOverridesDialectDefault() {
        assertEquals("jdbc:postgresql://db.example.internal:15432/orders",
                JdbcUrlSupport.buildUrl(base("POSTGRES") + [port: 15432L], true))
    }
    @Test void rejectsUnknownDialect() {
        assertThrows(IllegalArgumentException) { JdbcUrlSupport.buildUrl(base("ORACLE")) }
    }
    @Test void mysqlHardenedPropertiesAlwaysPresent() {
        Properties p = JdbcUrlSupport.connectionProperties(base("MYSQL"))
        assertEquals("false", p.getProperty("allowLoadLocalInfile"))
        assertEquals("false", p.getProperty("allowUrlInLocalInfile"))
        assertEquals("false", p.getProperty("allowMultiQueries"))
        assertNull(p.getProperty("autoDeserialize"))
        assertEquals("true", p.getProperty("useCursorFetch"))
        assertEquals("VERIFY_IDENTITY", p.getProperty("sslMode"))
        assertEquals("10000", p.getProperty("connectTimeout"))   // Connector/J: milliseconds
        assertEquals("300000", p.getProperty("socketTimeout"))   // Connector/J: milliseconds
        assertEquals("darpan_ro", p.getProperty("user"))
    }
    @Test void postgresProperties() {
        Properties p = JdbcUrlSupport.connectionProperties(base("POSTGRES"))
        assertEquals("verify-full", p.getProperty("sslmode"))
        assertEquals("10", p.getProperty("connectTimeout"))      // pgjdbc: SECONDS
        assertEquals("300", p.getProperty("socketTimeout"))
        assertEquals("always", p.getProperty("readOnlyMode"))
    }
    @Test void db2Properties() {
        Properties p = JdbcUrlSupport.connectionProperties(base("DB2"))
        assertEquals("true", p.getProperty("sslConnection"))
        assertEquals("10", p.getProperty("loginTimeout"))
        assertEquals("darpan_ro", p.getProperty("user"))
    }
    /**
     * DAR-OPS-029 OC230. JCC's automatic client reroute connects to whatever alternate server the database names in its
     * connect reply, on a later communication failure: a hostile Db2 server could send Darpan to an internal host that was
     * never vetted. Every reroute switch is off, with or without TLS (a tenant-supplied CA signs any name).
     */
    @Test void db2ClientRerouteIsOff() {
        [base("DB2"), base("DB2") + [requireTls: "N"]].each { Map config ->
            Properties p = JdbcUrlSupport.connectionProperties(config)
            assertEquals("0", p.getProperty("maxRetriesForClientReroute"))
            assertEquals("0", p.getProperty("retryIntervalForClientReroute"))
            assertEquals("2", p.getProperty("enableClientAffinitiesList"))       // DB2BaseDataSource.NO
            assertEquals("2", p.getProperty("enableSeamlessFailover"))
            assertEquals("2", p.getProperty("enableAlternateServerListFirstConnect"))
            assertEquals("false", p.getProperty("enableSysplexWLB"))
            assertNull(p.getProperty("clientRerouteAlternateServerName"))
            assertNull(p.getProperty("clientRerouteAlternatePortNumber"))
        }
    }
    @Test void tlsOffMapsPerDialect() {
        assertEquals("PREFERRED", JdbcUrlSupport.connectionProperties(base("MYSQL") + [requireTls: "N"]).getProperty("sslMode"))
        assertEquals("prefer", JdbcUrlSupport.connectionProperties(base("POSTGRES") + [requireTls: "N"]).getProperty("sslmode"))
        assertEquals("false", JdbcUrlSupport.connectionProperties(base("DB2") + [requireTls: "N"]).getProperty("sslConnection"))
    }
    @Test void readOnlySessionStatementsPerDialect() {
        assertEquals(["SET SESSION TRANSACTION READ ONLY"], JdbcUrlSupport.readOnlySessionStatements("MYSQL"))
        assertEquals(["SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY"], JdbcUrlSupport.readOnlySessionStatements("POSTGRES"))
        assertEquals([], JdbcUrlSupport.readOnlySessionStatements("DB2"))   // DB2 known → [] is valid, NOT a throw
    }
    @Test void readOnlySessionStatementsFailsClosedOnUnknownDialect() {
        assertThrows(IllegalArgumentException) { JdbcUrlSupport.readOnlySessionStatements("BADVALUE") }
    }
    @Test void testQueryPerDialect() {
        assertEquals("SELECT 1", JdbcUrlSupport.testQuery("MYSQL"))
        assertEquals("SELECT 1", JdbcUrlSupport.testQuery("POSTGRES"))
        assertEquals("SELECT 1 FROM SYSIBM.SYSDUMMY1", JdbcUrlSupport.testQuery("DB2"))
    }
    @Test void testQueryFailsClosedOnUnknownDialect() {
        assertThrows(IllegalArgumentException) { JdbcUrlSupport.testQuery("nope") }
    }
    @Test void rejectsHostWithUrlMetaCharacters() {
        ["db/evil", "db?x=1", "db&y=2", "db host", "db:3306"].each { bad ->
            assertThrows(IllegalArgumentException) { JdbcUrlSupport.buildUrl(base() + [host: bad]) }
        }
    }
    @Test void rejectsDatabaseNameWithMetaCharacters() {
        assertThrows(IllegalArgumentException) { JdbcUrlSupport.buildUrl(base() + [databaseName: "orders?autoDeserialize=true"]) }
    }
    @Test void rejectsOutOfRangePort() {
        assertThrows(IllegalArgumentException) { JdbcUrlSupport.buildUrl(base() + [port: 70000L]) }
    }

    // ── host guard (2026-08-19) ───────────────────────────────────────────────
    // Without this, a tenant-supplied host turns the Darpan server into an internal port
    // scanner: connect latency and error text alone reveal what is listening.

    @Test void rejectsLoopbackHost() {
        def e = assertThrows(IllegalArgumentException) { JdbcUrlSupport.assertHostAllowed("localhost", false) }
        assertTrue(e.message.contains("non-routable"))
    }

    @Test void rejectsRfc1918Host() {
        assertThrows(IllegalArgumentException) { JdbcUrlSupport.assertHostAllowed("10.0.0.5", false) }
        assertThrows(IllegalArgumentException) { JdbcUrlSupport.assertHostAllowed("192.168.1.1", false) }
        assertThrows(IllegalArgumentException) { JdbcUrlSupport.assertHostAllowed("172.16.0.1", false) }
    }

    @Test void rejectsCloudMetadataAddress() {
        assertThrows(IllegalArgumentException) { JdbcUrlSupport.assertHostAllowed("169.254.169.254", false) }
    }

    @Test void allowsPrivateHostWhenOverrideEnabled() {
        JdbcUrlSupport.assertHostAllowed("127.0.0.1", true)   // must not throw
    }

    @Test void unresolvableHostIsRejectedNotSilentlyAllowed() {
        def e = assertThrows(IllegalArgumentException) {
            JdbcUrlSupport.assertHostAllowed("no-such-host.invalid", false)
        }
        assertTrue(e.message.contains("Cannot resolve"))
    }

    @Test void buildUrlAppliesTheHostGuard() {
        Map cfg = base("MYSQL"); cfg.host = "127.0.0.1"
        assertThrows(IllegalArgumentException) { JdbcUrlSupport.buildUrl(cfg, false) }
        assertEquals("jdbc:mysql://127.0.0.1:3306/orders", JdbcUrlSupport.buildUrl(cfg, true))
    }

    /**
     * DAR-OPS-029 S43 OC201. IPv6 unique-local space (fc00::/7) is internal too: it holds AWS's IPv6 instance-metadata
     * endpoint fd00:ec2::254, and Java's isSiteLocalAddress covers only the old fec0::/10. Loopback, link-local and an
     * IPv4-mapped private address are refused the same way; a public IPv6 address is not.
     */
    @Test void internalIpv6AddressesAreRefused() {
        ["fd00:ec2::254", "fc00::1", "fdff:ffff::1", "::1", "fe80::1", "::ffff:10.0.0.1", "::ffff:169.254.169.254", "::ffff:127.0.0.1"].each { String host ->
            assertThrows(IllegalArgumentException, { JdbcUrlSupport.assertHostAllowed(host, false) } as org.junit.jupiter.api.function.Executable, host)
        }
        JdbcUrlSupport.assertHostAllowed("2600:1f18::1", false)
        JdbcUrlSupport.assertHostAllowed("203.0.113.10", false)
    }
}
