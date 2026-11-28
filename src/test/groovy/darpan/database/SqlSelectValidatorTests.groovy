package darpan.database

import org.junit.jupiter.api.Test
import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue

class SqlSelectValidatorTests {
    private static boolean ok(String sql) { SqlSelectValidator.validate(sql).isEmpty() }

    @Test void acceptsPlainSelect() { assertTrue(ok("SELECT id, total FROM orders")) }
    @Test void acceptsWindowedSelect() {
        assertTrue(ok("SELECT o.id, o.total FROM orders o WHERE o.updated_at BETWEEN :windowStart AND :windowEnd"))
    }
    @Test void acceptsJoinsAndCte() {
        assertTrue(ok("WITH r AS (SELECT order_id, SUM(amount) amt FROM refunds GROUP BY order_id) " +
                "SELECT o.id, r.amt FROM orders o LEFT JOIN r ON r.order_id = o.id"))
    }
    @Test void acceptsKeywordsInsideStringLiterals() {
        assertTrue(ok("SELECT id FROM orders WHERE status = 'DROPPED' AND note != 'do not UPDATE'"))
    }

    @Test void rejectsNonSelectFirstKeyword() { assertFalse(ok("UPDATE orders SET total = 0")) }
    @Test void rejectsSecondStatement() { assertFalse(ok("SELECT 1; DROP TABLE orders")) }
    @Test void rejectsTrailingSemicolon() { assertFalse(ok("SELECT 1;")) }
    @Test void rejectsInto() { assertFalse(ok("SELECT * FROM orders INTO OUTFILE '/tmp/x'")) }
    @Test void rejectsForUpdate() { assertFalse(ok("SELECT id FROM orders FOR UPDATE")) }
    @Test void rejectsLockInShareMode() { assertFalse(ok("SELECT id FROM orders LOCK IN SHARE MODE")) }
    @Test void rejectsDeniedTokenEvenNested() { assertFalse(ok("SELECT (CALL something()) FROM dual")) }
    @Test void rejectsUnknownNamedPlaceholder() { assertFalse(ok("SELECT id FROM orders WHERE tenant = :tenantId")) }
    @Test void rejectsUserVariables() { assertFalse(ok("SELECT @rownum := 1 FROM orders")) }
    @Test void rejectsCommentSmuggledKeyword() { assertFalse(ok("SELECT 1 /* x */ ; DELETE FROM orders -- y")) }
    @Test void rejectsPostgresCopy() { assertFalse(ok('COPY orders TO \'/tmp/x\'')) }
    @Test void rejectsPostgresDoBlock() { assertFalse(ok('DO $x$ BEGIN NULL END $x$')) }
    @Test void rejectsBlankSql() { assertFalse(ok("   ")) }

    // --- Golden witnesses for the comment/quote-order and executable-comment bypasses ---

    @Test void rejectsCommentQuoteOrderBypassIntoOutfile() {
        assertFalse(ok("SELECT * FROM orders -- '\nINTO OUTFILE '/tmp/x.csv' -- '"))
    }

    @Test void rejectsCommentQuoteOrderBypassForUpdate() {
        assertFalse(ok("SELECT id FROM orders WHERE x = 1 -- '\nFOR UPDATE -- '"))
    }

    @Test void rejectsExecutableVersionComment() {
        assertFalse(ok("SELECT 1 /*!50000 ; DROP TABLE orders*/"))
    }

    // --- Unterminated constructs must fail CLOSED, never silently swallow trailing SQL ---

    @Test void rejectsUnterminatedStringLiteral() {
        assertFalse(ok("SELECT * FROM orders WHERE note = 'unterminated ; DROP TABLE orders"))
    }

    @Test void rejectsUnterminatedBlockComment() {
        assertFalse(ok("SELECT * FROM orders /* unterminated ; DROP TABLE orders"))
    }

    // --- Defensive cases: comment-like sequences inside real string literals must stay inert ---

    @Test void acceptsDoubleDashInsideStringLiteral() {
        assertTrue(ok("SELECT id FROM t WHERE note = 'a -- b'"))
    }

    @Test void acceptsBlockCommentOpenerInsideStringLiteral() {
        assertTrue(ok("SELECT id FROM t WHERE note = 'a /* b'"))
    }

    /**
     * DAR-OPS-029 S43 OC203. MySQL reads a backslash before a quote as an escaped quote; Postgres (standard_conforming_strings,
     * its default) ends the string at the backslash. Where the two disagree, text the validator took for a string is live
     * SQL to Postgres, so a backslash before a quote inside a literal is refused. A doubled quote reads the same everywhere.
     */
    @Test void aBackslashBeforeAQuoteInsideALiteralIsRefused() {
        ["SELECT 'it\\'s' AS x", "SELECT 'a\\' AS x FROM t WHERE ''=''", 'SELECT "a\\"" AS x'].each { String sql ->
            assertTrue(SqlSelectValidator.validate(sql).contains("A backslash before a quote is not allowed in a string; write '' for a quote."),
                    "${sql}: ${SqlSelectValidator.validate(sql)}")
        }
        assertEquals([], SqlSelectValidator.validate("SELECT 'it''s' AS x, 'C:\\path' AS p"))
    }

    /**
     * DAR-OPS-029 OC229 (GAP-18). The validator lexed every dialect one way, so text it read as a comment or a string was
     * live SQL to the database: # is XOR on Postgres (and MySQL's line comment), $tag$ opens a Postgres string, MySQL reads
     * --x as minus minus x, Postgres nests block comments, and a MySQL `name` can hold a quote. Each is refused.
     */
    @Test void sqlThatADatabaseReadsDifferentlyFromTheValidatorIsRefused() {
        [
                "SELECT 1 # 1; COMMIT; BEGIN READ WRITE; DELETE FROM orders; COMMIT",   // Postgres: # is XOR, the rest runs
                "SELECT \$\$'\$\$ AS a; DELETE FROM t; SELECT \$\$'\$\$",                 // Postgres dollar quotes
                "SELECT \$x\$ ' \$x\$ AS a FROM t WHERE '' = ''",
                "SELECT 1--1 INTO OUTFILE '/x'",                                        // MySQL: --1 is minus minus 1
                "SELECT 1 /* /* */ ' */ ; DELETE FROM t; SELECT 1 /* ' */",           // Postgres nests block comments
                "SELECT `'` FROM t INTO OUTFILE '/x' WHERE `'` = 1",                    // MySQL: a quote inside a `name`
                "SELECT 1 -- ;\nFROM t",                                               // a semicolon, even in a comment
                "SELECT 1 /* ; */ FROM t",
        ].each { String sql -> assertFalse(ok(sql), "${sql}: ${SqlSelectValidator.validate(sql)}") }
    }

    /** OC229: functions with side effects outside the read are refused even inside a SELECT. */
    @Test void sideEffectFunctionsAreRefused() {
        ["SELECT dblink_exec('host=x', 'DELETE FROM t')", "SELECT pg_terminate_backend(42)", "SELECT pg_cancel_backend(42)",
         "SELECT lo_import('/etc/passwd')", "SELECT lo_export(1, '/tmp/x')", "SELECT pg_read_file('/etc/passwd')",
         "SELECT set_config('default_transaction_read_only', 'off', false)", "SELECT load_file('/etc/passwd')"].each { String sql ->
            assertFalse(ok(sql), sql)
        }
    }

    /** OC229: what the stricter lexing still accepts. */
    @Test void ordinarySqlStillValidates() {
        ["SELECT id FROM orders -- the open ones\nWHERE status = 'OPEN'",
         "SELECT id /* note */ FROM orders",
         "SELECT id FROM orders WHERE note = '# \$1 ; -- /*'",
         "SELECT \"ORD#\" FROM orders",
         "SELECT `order id` FROM orders",
         "SELECT total - -1 FROM orders",
         "SELECT id FROM orders --"].each { String sql -> assertEquals([], SqlSelectValidator.validate(sql), sql) }
    }
}
