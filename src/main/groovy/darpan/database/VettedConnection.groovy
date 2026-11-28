package darpan.database

import darpan.common.SecretRedactor
import darpan.facade.common.OutboundHttpPolicy
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.sql.Connection
import java.sql.DriverManager
import java.util.function.Function

/**
 * DAR-OPS-029 S43 OC201. Opens a tenant database connection to the address its host was vetted at. The host is resolved
 * once (OutboundHttpPolicy.resolveVetted: the outbound policy's address rules, no copy) and the driver is made to connect
 * to that address, so a name that answers a public address to the check and a private one to the driver (DNS
 * rebinding) cannot reach 127.0.0.1 or a VPC database.
 *
 * <ul>
 * <li>MySQL and PostgreSQL: the URL keeps the name, which TLS verifies (Connector/J SocketConnection.getHost, pgjdbc
 * HostSpec.getHost); the driver's socket factory (PinnedMysqlSocketFactory, PinnedPgSocketFactory) connects to the vetted
 * address, which travels in the connection's own properties (PIN_HOST, PIN_ADDRESS). OC230: not a thread-local, because
 * Connector/J cancels a timed-out query from a new session on its own timer thread; the properties reach that one too.</li>
 * <li>Db2: JCC has no socket-factory hook. With TLS required the URL keeps the name: a rebound connection cannot pass TLS
 * identity for it, so nothing is read; the residual TCP-connect probe (timing, error text) is accepted (Coordinator
 * 2026-11-28). Without TLS there is no identity to lose, so the URL names the vetted address.</li>
 * </ul>
 * The deployment switch database_source_allow_private_hosts (integration tests against local containers) skips vetting
 * and pinning, as before.
 */
class VettedConnection {
    private static final Logger logger = LoggerFactory.getLogger(VettedConnection)

    /** Driver properties carrying the vetted name and address (an IP literal) to the pinned socket factories. Neither driver sends them to the server. */
    static final String PIN_HOST = "darpanVettedHost"
    static final String PIN_ADDRESS = "darpanVettedAddress"

    /** The system resolver; a name that does not resolve answers no address (resolveVetted then refuses it). */
    static final Function<String, InetAddress[]> DNS = { String host ->
        try {
            return InetAddress.getAllByName(host)
        } catch (UnknownHostException ignored) {
            return new InetAddress[0]
        }
    } as Function<String, InetAddress[]>

    /** The URL, connection properties and vetted address a connection to config's database uses (address null when private hosts are allowed). */
    static Map target(Map config, boolean allowPrivateHosts = JdbcUrlSupport.privateHostsAllowed(), Function<String, InetAddress[]> lookup = DNS) {
        String dialect = JdbcUrlSupport.dialectOf(config)
        Properties properties = JdbcUrlSupport.connectionProperties(config)
        if (allowPrivateHosts) return [url: JdbcUrlSupport.buildUrl(config, true), driverProperties: properties, address: null]
        String url = JdbcUrlSupport.buildUrl(config, true)   // the name, checked for shape only; vetted below, once
        String host = config.host.toString().trim()
        InetAddress address = JdbcUrlSupport.assertHostAllowed(host, false, lookup)[0]
        boolean tls = "Y".equalsIgnoreCase(config.requireTls?.toString() ?: "Y")
        switch (dialect) {
            case "MYSQL": pin(properties, PinnedMysqlSocketFactory.name, host, address); break
            case "POSTGRES": pin(properties, PinnedPgSocketFactory.name, host, address); break
            case "DB2":
                if (!tls) url = url.replaceFirst("//" + java.util.regex.Pattern.quote(host) + ":", "//" + literal(address) + ":")
                break
        }
        boolean unpinned = dialect == "DB2" && tls
        String endpoint = "${host}:${(config.port ?: JdbcUrlSupport.defaultPort(dialect)) as long}".toString()
        return [url: url, driverProperties: properties, address: address, host: host, unpinned: unpinned, endpoint: endpoint]
    }

    /** The driver's own connect: DriverManager.getConnection(url, properties). */
    static final Closure<Connection> DRIVER = { String url, Properties properties -> DriverManager.getConnection(url, properties) }

    private static void pin(Properties properties, String socketFactory, String host, InetAddress address) {
        properties.setProperty("socketFactory", socketFactory)
        properties.setProperty(PIN_HOST, host)
        properties.setProperty(PIN_ADDRESS, address.hostAddress)
    }

    /** connect(url, properties) to target(config), DRIVER in production. */
    static Connection open(Map config, Closure<Connection> connect = DRIVER) {
        Map t = target(config)
        try {
            return connect.call(t.url as String, t.get("driverProperties") as Properties)
        } catch (java.sql.SQLException e) {
            if (!t.unpinned) throw e
            // OC226: Db2 with TLS is not pinned, so the driver's connect error could say what answered at a rebound internal
            // address. The tenant sees the host and port only; the redacted driver text goes to the log (the alerts digest).
            logger.warn("Db2 TLS connection to {} failed: {}", t.endpoint, SecretRedactor.redact(e.message ?: e.class.simpleName))
            throw new java.sql.SQLException("Could not connect to ${t.endpoint} over TLS.".toString(), (String) e.SQLState)
        }
    }

    /** The address as a URL host: IPv6 in brackets. */
    private static String literal(InetAddress address) {
        return address instanceof Inet6Address ? "[" + address.hostAddress + "]" : address.hostAddress
    }

    /**
     * The pinned address for host, or an IOException: a factory with no pin, or asked for another host, never connects.
     * pinnedAddress is the IP literal target() wrote, so InetAddress.getByName only parses it (no lookup).
     */
    static InetAddress pinnedFor(String pinnedHost, String pinnedAddress, String host) throws IOException {
        if (!pinnedHost || !pinnedAddress) throw new IOException("No vetted address to connect to.")
        if (host != null && !host.equalsIgnoreCase(pinnedHost)) {
            throw new IOException("Refusing to connect to ${host}: the vetted host is ${pinnedHost}.".toString())
        }
        return InetAddress.getByName(pinnedAddress)
    }
}
