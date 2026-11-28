package darpan.database

import com.mysql.cj.conf.PropertySet
import com.mysql.cj.protocol.StandardSocketFactory

/**
 * DAR-OPS-029 S43 OC201. Connector/J's socketFactory for a vetted connection. Connector/J builds one per connection on the
 * thread that opens it, so the pin is read here, once, and the socket connects to the vetted address. TLS VERIFY_IDENTITY
 * still checks the URL's name (ExportControlled reads SocketConnection.getHost, not this factory's host).
 */
class PinnedMysqlSocketFactory extends StandardSocketFactory {
    private final Map pin = VettedConnection.PIN.get()

    @Override
    <T extends Closeable> T connect(String hostname, int portNumber, PropertySet pset, int loginTimeout) throws IOException {
        return super.connect(VettedConnection.pinnedFor(pin, hostname).hostAddress, portNumber, pset, loginTimeout)
    }
}
