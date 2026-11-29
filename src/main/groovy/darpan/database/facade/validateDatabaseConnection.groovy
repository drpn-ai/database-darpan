import darpan.database.JdbcUrlSupport
import darpan.facade.common.TenantAccessSupport

import darpan.database.VettedConnection

import java.sql.Connection

// OC200: connecting with a saved credential, or with credentials the caller types, takes run access, as the saves do.
if (!TenantAccessSupport.canRunActiveTenantReconciliation(ec)) {
    ok = false; error = "You do not have permission to run database queries in this tenant."; return
}

Map config
if (databaseSourceConfigId) {
    def row = ec.entity.find("darpan.database.DatabaseSourceConfig")
            .condition("databaseSourceConfigId", databaseSourceConfigId).disableAuthz().useCache(false).one()
    if (darpan.facade.common.ConnectionBin.isBinned(row)) row = null   // DAR-BE-420: a binned connection answers as a missing one
    TenantAccessSupport.requireTenantRecordAccess(ec, row,
            "Database connection ${databaseSourceConfigId} not found.")
    if (ec.message.hasError()) { ok = false; error = ec.message.getErrors().join("; "); ec.message.clearErrors(); return }
    config = new HashMap(row)
} else {
    // Transient (pre-save "Test Connection") path: dialect must be threaded through explicitly, or
    // JdbcUrlSupport.dialectOf defaults it to MYSQL — building a jdbc:mysql:// URL against a
    // Postgres/Db2 host. The saved-config branch above is unaffected: configRow already carries dialect.
    config = [host: host, port: port, databaseName: databaseName, username: username,
              password: password, dialect: dialect, requireTls: requireTls ?: "Y", connectTimeoutSeconds: connectTimeoutSeconds ?: 10L]
}

Connection conn = null
try {
    conn = VettedConnection.open(config)
    def st = conn.createStatement()
    try {
        st.setQueryTimeout(10)
        st.executeQuery(JdbcUrlSupport.testQuery(JdbcUrlSupport.dialectOf(config))).close()
    } finally {
        st.close()
    }
    serverVersion = conn.metaData.databaseProductVersion
    ok = true
    error = null
} catch (Exception e) {
    ok = false
    error = "${e.class.simpleName}: ${e.message}".toString()
} finally {
    if (conn != null) try { conn.close() } catch (Exception ignored) { }
}
