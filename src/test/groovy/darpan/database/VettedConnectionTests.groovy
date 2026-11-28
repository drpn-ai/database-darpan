package darpan.database

import org.junit.jupiter.api.Test

import java.sql.Connection
import java.util.function.Function

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-OPS-029 S43 OC201. A database host is resolved once, vetted by the outbound policy's address rules, and the
 * connection goes to that address. The check used to resolve the name and then let the JDBC driver resolve it again, so a
 * name with a zero TTL could pass as public and then connect to 127.0.0.1 or a 10.x database (DNS rebinding).
 */
class VettedConnectionTests {

    private static Map config(String dialect, String tls = "Y") {
        [dialect: dialect, host: "db.rebind.example", databaseName: "orders", username: "ro", password: "pw", requireTls: tls]
    }

    /** A resolver that answers a public address first and loopback after: what a rebinding name does. */
    private static Map rebinding() {
        List<String> asked = []
        Function<String, InetAddress[]> lookup = { String host ->
            asked << host
            return [InetAddress.getByName(asked.size() == 1 ? "203.0.113.10" : "127.0.0.1")] as InetAddress[]
        } as Function<String, InetAddress[]>
        return [lookup: lookup, asked: asked]
    }

    @Test
    void mysqlAndPostgresConnectToTheOneVettedAddressAndKeepTheNameForTls() {
        ["MYSQL", "POSTGRES"].each { String dialect ->
            Map r = rebinding()
            Map target = VettedConnection.target(config(dialect), false, r.lookup as Function<String, InetAddress[]>)
            assertEquals(["db.rebind.example"], r.asked, "${dialect}: resolved once")
            assertEquals(InetAddress.getByName("203.0.113.10"), target.address, dialect)
            assertTrue((target.url as String).contains("//db.rebind.example:"), "${dialect}: TLS verifies the name: ${target.url}")
            assertEquals(dialect == "MYSQL" ? PinnedMysqlSocketFactory.name : PinnedPgSocketFactory.name,
                    (target.get("driverProperties") as Properties).getProperty("socketFactory"), dialect)
        }
    }

    @Test
    void db2WithTlsKeepsTheNameAndWithoutTlsConnectsByTheVettedAddress() {
        Map tls = VettedConnection.target(config("DB2", "Y"), false, rebinding().lookup as Function<String, InetAddress[]>)
        assertTrue((tls.url as String).startsWith("jdbc:db2://db.rebind.example:"), tls.url as String)
        Map plain = VettedConnection.target(config("DB2", "N"), false, rebinding().lookup as Function<String, InetAddress[]>)
        assertEquals("jdbc:db2://203.0.113.10:50000/orders", plain.url)
    }

    @Test
    void aNameThatResolvesInsideIsRefused() {
        ["10.0.0.5", "100.64.0.1", "0.1.2.3", "240.0.0.1", "fd00:ec2::254", "127.0.0.1"].each { String inside ->
            Function<String, InetAddress[]> lookup = { String h -> [InetAddress.getByName(inside)] as InetAddress[] } as Function<String, InetAddress[]>
            assertThrows(IllegalArgumentException, { VettedConnection.target(config("POSTGRES"), false, lookup) } as org.junit.jupiter.api.function.Executable, inside)
        }
    }

    /** The Postgres socket connects to the pinned address whatever name the driver hands it. */
    @Test
    void thePinnedPostgresSocketConnectsToThePinNotTheName() {
        ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        try {
            VettedConnection.PIN.set([host: "db.rebind.example", address: InetAddress.getByName("127.0.0.1")])
            PinnedPgSocketFactory factory
            try {
                factory = new PinnedPgSocketFactory()
            } finally {
                VettedConnection.PIN.remove()
            }
            Socket s = factory.createSocket()
            s.connect(InetSocketAddress.createUnresolved("db.rebind.example", server.localPort), 2000)
            assertTrue(s.connected)
            s.close()
            assertThrows(IOException, {
                factory.createSocket().connect(InetSocketAddress.createUnresolved("other.example", server.localPort), 2000)
            } as org.junit.jupiter.api.function.Executable, "a name it was not pinned for is refused")
        } finally {
            server.close()
        }
    }

    @Test
    void aFactoryMadeWithNoPinRefusesToConnect() {
        assertThrows(IOException, { new PinnedPgSocketFactory().createSocket().connect(new InetSocketAddress("127.0.0.1", 1), 500) }
                as org.junit.jupiter.api.function.Executable)
    }

    /**
     * DAR-OPS-029 S43 OC226. Db2 with TLS is the one connection not pinned to its vetted address (JCC has no socket-factory
     * hook), so a rebound name could still reach an internal port. The driver's connect error would say what answered there,
     * so the tenant sees only that the TLS connection failed; the raw text goes to the server log. Pinned connections keep it.
     */
    @Test
    void aDb2TlsConnectFailureNamesOnlyTheHostAndPort() {
        Closure<Connection> refused = { String url, Properties p ->
            throw new java.sql.SQLException("[jcc][t4][2043][11550] A communication error: Connection refused 10.0.0.7:50000")
        }
        Map db2 = [dialect: "DB2", host: "203.0.113.10", databaseName: "orders", username: "ro", password: "pw"]
        def e = assertThrows(java.sql.SQLException, { VettedConnection.open(db2 + [requireTls: "Y", caCertPem: null], refused) } as org.junit.jupiter.api.function.Executable)
        assertEquals("Could not connect to 203.0.113.10:50000 over TLS.", e.message)
        e = assertThrows(java.sql.SQLException, { VettedConnection.open(db2 + [requireTls: "N"], refused) } as org.junit.jupiter.api.function.Executable)
        assertTrue(e.message.contains("Connection refused"), "a pinned Db2 connection keeps the driver's text: ${e.message}")
        Map pg = [dialect: "POSTGRES", host: "203.0.113.10", databaseName: "orders", username: "ro", password: "pw", requireTls: "N"]
        e = assertThrows(java.sql.SQLException, { VettedConnection.open(pg, refused) } as org.junit.jupiter.api.function.Executable)
        assertTrue(e.message.contains("Connection refused"), e.message)
    }
}
