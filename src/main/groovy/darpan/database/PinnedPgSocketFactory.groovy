package darpan.database

import javax.net.SocketFactory

/**
 * DAR-OPS-029 S43 OC201, OC230. pgjdbc's socketFactory for a vetted connection. pgjdbc makes it with the connection's
 * properties (ObjectFactory tries a Properties constructor first), so the pin comes from there, never from the opening
 * thread; its sockets (the connection's and a later cancel request's, on any thread) connect to the vetted address
 * whatever name pgjdbc hands them. TLS still verifies the URL's name.
 */
class PinnedPgSocketFactory extends SocketFactory {
    private final String pinnedHost
    private final String pinnedAddress

    PinnedPgSocketFactory(Properties info) {
        pinnedHost = info?.getProperty(VettedConnection.PIN_HOST)
        pinnedAddress = info?.getProperty(VettedConnection.PIN_ADDRESS)
    }

    @Override
    Socket createSocket() { return new PinnedSocket(pinnedHost, pinnedAddress) }

    @Override
    Socket createSocket(String host, int port) { return connected(host, port) }

    @Override
    Socket createSocket(String host, int port, InetAddress localHost, int localPort) { return connected(host, port) }

    @Override
    Socket createSocket(InetAddress host, int port) { return connected(host.hostName, port) }

    @Override
    Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) { return connected(address.hostName, port) }

    private Socket connected(String host, int port) {
        Socket s = new PinnedSocket(pinnedHost, pinnedAddress)
        s.connect(InetSocketAddress.createUnresolved(host, port))
        return s
    }

    /** A socket whose connect goes to the pinned address, keeping the port asked for. */
    static class PinnedSocket extends Socket {
        private final String pinnedHost
        private final String pinnedAddress
        PinnedSocket(String pinnedHost, String pinnedAddress) { this.pinnedHost = pinnedHost; this.pinnedAddress = pinnedAddress }

        @Override
        void connect(SocketAddress endpoint, int timeout) throws IOException {
            InetSocketAddress asked = (InetSocketAddress) endpoint
            super.connect(new InetSocketAddress(VettedConnection.pinnedFor(pinnedHost, pinnedAddress, asked.hostString), asked.port), timeout)
        }
    }
}
