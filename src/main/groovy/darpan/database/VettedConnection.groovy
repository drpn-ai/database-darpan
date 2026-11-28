package darpan.database

import darpan.facade.common.OutboundHttpPolicy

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
 * address.</li>
 * <li>Db2: JCC has no socket-factory hook. With TLS required the URL keeps the name: a rebound connection cannot pass TLS
 * identity for it, so nothing is read; the residual TCP-connect probe (timing, error text) is accepted (Coordinator
 * 2026-11-28). Without TLS there is no identity to lose, so the URL names the vetted address.</li>
 * </ul>
 * The deployment switch database_source_allow_private_hosts (integration tests against local containers) skips vetting
 * and pinning, as before.
 */
class VettedConnection {
    /** The vetted [host, address] for the connection being opened on this thread; read by the pinned socket factories. */
    static final ThreadLocal<Map> PIN = new ThreadLocal<Map>()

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
            case "MYSQL": properties.setProperty("socketFactory", PinnedMysqlSocketFactory.name); break
            case "POSTGRES": properties.setProperty("socketFactory", PinnedPgSocketFactory.name); break
            case "DB2":
                if (!tls) url = url.replaceFirst("//" + java.util.regex.Pattern.quote(host) + ":", "//" + literal(address) + ":")
                break
        }
        return [url: url, driverProperties: properties, address: address, host: host]
    }

    /** DriverManager.getConnection to target(config): the vetted address is pinned for this thread while the driver connects. */
    static Connection open(Map config) {
        Map t = target(config)
        if (t.address != null) PIN.set([host: t.host, address: t.address])
        try {
            return DriverManager.getConnection(t.url as String, t.get("driverProperties") as Properties)
        } finally {
            PIN.remove()
        }
    }

    /** The address as a URL host: IPv6 in brackets. */
    private static String literal(InetAddress address) {
        return address instanceof Inet6Address ? "[" + address.hostAddress + "]" : address.hostAddress
    }

    /** The pinned address for host, or an IOException: a factory made with no pin, or asked for another host, never connects. */
    static InetAddress pinnedFor(Map pin, String host) throws IOException {
        if (pin == null || pin.address == null) throw new IOException("No vetted address to connect to.")
        if (host != null && !host.equalsIgnoreCase(pin.host as String)) {
            throw new IOException("Refusing to connect to ${host}: the vetted host is ${pin.host}.".toString())
        }
        return pin.address as InetAddress
    }
}
