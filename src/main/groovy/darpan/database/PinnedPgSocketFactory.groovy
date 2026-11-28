package darpan.database

import javax.net.SocketFactory

/**
 * DAR-OPS-029 S43 OC201. pgjdbc's socketFactory for a vetted connection. pgjdbc builds one per connection on the thread
 * that opens it, so the pin is read here, once; its sockets (the connection's and a later cancel request's, on any
 * thread) connect to the vetted address whatever name pgjdbc hands them. TLS still verifies the URL's name.
 */
class PinnedPgSocketFactory extends SocketFactory {
    private final Map pin = VettedConnection.PIN.get()

    @Override
    Socket createSocket() { return new PinnedSocket(pin) }

    @Override
    Socket createSocket(String host, int port) { return connected(host, port) }

    @Override
    Socket createSocket(String host, int port, InetAddress localHost, int localPort) { return connected(host, port) }

    @Override
    Socket createSocket(InetAddress host, int port) { return connected(host.hostName, port) }

    @Override
    Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) { return connected(address.hostName, port) }

    private Socket connected(String host, int port) {
        Socket s = new PinnedSocket(pin)
        s.connect(InetSocketAddress.createUnresolved(host, port))
        return s
    }

    /** A socket whose connect goes to the pinned address, keeping the port asked for. */
    static class PinnedSocket extends Socket {
        private final Map pin
        PinnedSocket(Map pin) { this.pin = pin }

        @Override
        void connect(SocketAddress endpoint, int timeout) throws IOException {
            InetSocketAddress asked = (InetSocketAddress) endpoint
            super.connect(new InetSocketAddress(VettedConnection.pinnedFor(pin, asked.hostString), asked.port), timeout)
        }
    }
}
