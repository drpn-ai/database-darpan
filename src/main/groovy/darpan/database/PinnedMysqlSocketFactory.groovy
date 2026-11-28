package darpan.database

import com.mysql.cj.conf.PropertySet
import com.mysql.cj.conf.RuntimeProperty
import com.mysql.cj.protocol.StandardSocketFactory

/**
 * DAR-OPS-029 S43 OC201, OC230. Connector/J's socketFactory for a vetted connection: the socket connects to the vetted
 * address. The pin is read from the connection's PropertySet at connect (Connector/J keeps a property it does not know as a
 * user-defined string), because the driver also makes a factory on its own timer thread to cancel a timed-out query
 * (CancelQueryTaskImpl: a new session with the same PropertySet), and that one must reach the same server to send KILL
 * QUERY. TLS VERIFY_IDENTITY still checks the URL's name (ExportControlled reads SocketConnection.getHost).
 */
class PinnedMysqlSocketFactory extends StandardSocketFactory {
    @Override
    <T extends Closeable> T connect(String hostname, int portNumber, PropertySet pset, int loginTimeout) throws IOException {
        String address = VettedConnection.pinnedFor(value(pset, VettedConnection.PIN_HOST), value(pset, VettedConnection.PIN_ADDRESS), hostname).hostAddress
        return super.connect(address, portNumber, pset, loginTimeout)
    }

    /** The property's value, or null when the set does not have it (Connector/J throws for an unknown name). */
    private static String value(PropertySet pset, String name) {
        try {
            RuntimeProperty<String> p = pset?.getStringProperty(name)
            return p?.getValue()
        } catch (RuntimeException ignored) {
            return null
        }
    }
}
