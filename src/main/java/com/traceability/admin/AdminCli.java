package com.traceability.admin;

import java.io.PrintStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/**
 * Super admin A1b — the admin user CLI. Same jar, no web server, no Spring context, no JobRunr: one JDBC connection as
 * {@code traced_admin} (the ADMIN_DB_* variables), nothing else.
 *
 * <pre>
 *   java -jar app.jar admin create-user &lt;email&gt;
 *   java -jar app.jar admin reset-passkeys &lt;email&gt;
 *   java -jar app.jar admin disable-user &lt;email&gt;
 *   java -jar app.jar admin list-users
 * </pre>
 * On the server: {@code docker compose -f deploy/docker-compose.yml exec app java -jar app.jar admin …}.
 *
 * <p>create-user and reset-passkeys print ONE single-use enrollment link (15 minutes, only on ADMIN_HOST, only for an
 * admin with zero passkeys) to this terminal — it is never emailed, logged or stored (only its peppered hash is). The
 * token rides in the URL fragment, so it never reaches nginx's access log or a Referer.
 */
public final class AdminCli {

    static final String USAGE = """
            usage: java -jar app.jar admin <command>
              create-user <email>     new founder; prints a single-use enrollment link (15 min)
              reset-passkeys <email>  removes every passkey, ends every session; prints a new enrollment link
              disable-user <email>    disables the admin and ends every session
              list-users              lists admins
            needs: ADMIN_DB_PASSWORD, ADMIN_SESSION_PEPPER, ADMIN_HOST (+ ADMIN_DB_URL or DATABASE_URL, ADMIN_DB_USER)""";

    private AdminCli() {}

    public static void main(String[] args) {
        int code = run(args, System.getenv(), System.out, System.err);
        System.exit(code);
    }

    /** @return the process exit code (0 ok, 1 failed, 2 usage) */
    public static int run(String[] args, Map<String, String> env, PrintStream out, PrintStream err) {
        if (args.length == 0) {
            err.println(USAGE);
            return 2;
        }
        String cmd = args[0];
        String[] rest = Arrays.copyOfRange(args, 1, args.length);
        boolean needsEmail = !cmd.equals("list-users");
        if (!Arrays.asList("create-user", "reset-passkeys", "disable-user", "list-users").contains(cmd)
                || (needsEmail && rest.length != 1) || (!needsEmail && rest.length != 0)) {
            err.println(USAGE);
            return 2;
        }
        String url = val(env, "ADMIN_DB_URL");
        if (url.isEmpty()) url = val(env, "DATABASE_URL");
        String user = val(env, "ADMIN_DB_USER");
        if (user.isEmpty()) user = "traced_admin";
        String password = env.getOrDefault("ADMIN_DB_PASSWORD", "");
        String pepper = env.getOrDefault("ADMIN_SESSION_PEPPER", "");
        String host = val(env, "ADMIN_HOST").toLowerCase(Locale.ROOT);
        if (url.isEmpty() || password.isEmpty() || pepper.isEmpty() || host.isEmpty()) {
            err.println("missing configuration: ADMIN_DB_PASSWORD, ADMIN_SESSION_PEPPER, ADMIN_HOST and "
                    + "ADMIN_DB_URL / DATABASE_URL must be set");
            return 1;
        }
        Properties props = new Properties();
        props.setProperty("user", user);
        props.setProperty("password", password);
        props.setProperty("connectTimeout", "10");
        props.setProperty("socketTimeout", "30");
        try (Connection c = DriverManager.getConnection(url, props)) {
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                s.execute("SET statement_timeout = '15s'");
            }
            int rc = switch (cmd) {
                case "create-user" -> createUser(c, normalize(rest[0]), pepper, host, out, err);
                case "reset-passkeys" -> resetPasskeys(c, normalize(rest[0]), pepper, host, out, err);
                case "disable-user" -> disableUser(c, normalize(rest[0]), out, err);
                default -> listUsers(c, out);
            };
            if (rc == 0) c.commit();
            else c.rollback();
            return rc;
        } catch (SQLException e) {
            // SQLState + class only: a message can echo values.
            err.println("database error (" + e.getSQLState() + ", " + e.getClass().getSimpleName() + ")");
            return 1;
        }
    }

    private static int createUser(Connection c, String email, String pepper, String host, PrintStream out,
                                  PrintStream err) throws SQLException {
        if (!email.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+") || email.length() > 320) {
            err.println("not an email address");
            return 1;
        }
        if (findUser(c, email) != null) {
            err.println("an admin with that email already exists (use reset-passkeys)");
            return 1;
        }
        UUID id;
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO admin_users (email, webauthn_user_handle) VALUES (?, ?) RETURNING id""")) {
            ps.setString(1, email);
            ps.setBytes(2, AdminTokens.randomBytes(32));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                id = rs.getObject(1, UUID.class);
            }
        }
        audit(c, id, "cli_create_user");
        String link = issueLink(c, id, pepper, host);
        out.println("Created admin " + email + ".");
        printLink(out, link, host);
        return 0;
    }

    private static int resetPasskeys(Connection c, String email, String pepper, String host, PrintStream out,
                                     PrintStream err) throws SQLException {
        UserRow u = findUser(c, email);
        if (u == null || u.disabled()) {
            err.println("no active admin with that email");
            return 1;
        }
        int removed = update(c, "UPDATE admin_webauthn_credentials SET removed_at = now() "
                + "WHERE admin_user_id = ? AND removed_at IS NULL", u.id());
        int ended = update(c, "UPDATE admin_sessions SET revoked_at = now(), revoked_reason = 'cli_reset_passkeys', "
                + "pending_ceremony = NULL WHERE admin_user_id = ? AND revoked_at IS NULL", u.id());
        // Any earlier link that wasn't used is void from now on.
        update(c, "UPDATE admin_enrollment_tokens SET used_at = now() WHERE admin_user_id = ? AND used_at IS NULL",
                u.id());
        audit(c, u.id(), "cli_reset_passkeys");
        String link = issueLink(c, u.id(), pepper, host);
        out.println("Removed " + removed + " passkey(s) and ended " + ended + " session(s) for " + email + ".");
        printLink(out, link, host);
        return 0;
    }

    private static int disableUser(Connection c, String email, PrintStream out, PrintStream err) throws SQLException {
        UserRow u = findUser(c, email);
        if (u == null || u.disabled()) {
            err.println("no active admin with that email");
            return 1;
        }
        update(c, "UPDATE admin_users SET disabled_at = now(), updated_at = now() WHERE id = ?", u.id());
        int ended = update(c, "UPDATE admin_sessions SET revoked_at = now(), revoked_reason = 'cli_disable_user', "
                + "pending_ceremony = NULL WHERE admin_user_id = ? AND revoked_at IS NULL", u.id());
        update(c, "UPDATE admin_enrollment_tokens SET used_at = now() WHERE admin_user_id = ? AND used_at IS NULL",
                u.id());
        audit(c, u.id(), "cli_disable_user");
        out.println("Disabled " + email + " and ended " + ended + " session(s).");
        return 0;
    }

    private static int listUsers(Connection c, PrintStream out) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT u.email, u.role, u.created_at, u.disabled_at, u.password_hash IS NOT NULL,
                       (SELECT count(*) FROM admin_webauthn_credentials w
                         WHERE w.admin_user_id = u.id AND w.removed_at IS NULL),
                       (SELECT max(s.created_at) FROM admin_sessions s
                         WHERE s.admin_user_id = u.id AND s.stage IN ('full', 'second_passkey'))
                  FROM admin_users u ORDER BY u.created_at, u.email""");
             ResultSet rs = ps.executeQuery()) {
            out.printf("%-40s %-8s %-9s %-8s %-8s %s%n", "email", "role", "status", "password", "passkeys",
                    "last sign-in");
            while (rs.next()) {
                out.printf("%-40s %-8s %-9s %-8s %-8d %s%n", rs.getString(1), rs.getString(2),
                        rs.getTimestamp(4) == null ? "active" : "disabled", rs.getBoolean(5) ? "set" : "not set",
                        rs.getLong(6), rs.getTimestamp(7) == null ? "never" : rs.getTimestamp(7).toInstant());
            }
        }
        return 0;
    }

    private static String issueLink(Connection c, UUID adminId, String pepper, String host) throws SQLException {
        String token = AdminTokens.newToken();
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO admin_enrollment_tokens (token_hash, admin_user_id, expires_at)
                VALUES (?, ?, now() + interval '15 minutes')""")) {
            ps.setBytes(1, AdminTokens.hash(pepper, AdminTokens.ENROLLMENT, token));
            ps.setObject(2, adminId);
            ps.executeUpdate();
        }
        return "https://" + host + "/enroll#t=" + token;
    }

    private static void printLink(PrintStream out, String link, String host) {
        out.println("Enrollment link — single use, expires in 15 minutes, works only on https://" + host
                + " for an admin with no passkeys. Do not paste it anywhere else:");
        out.println();
        out.println("  " + link);
        out.println();
    }

    private record UserRow(UUID id, boolean disabled) {}

    private static UserRow findUser(Connection c, String email) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id, disabled_at IS NOT NULL FROM admin_users WHERE email = ? FOR UPDATE")) {
            ps.setString(1, email);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new UserRow(rs.getObject(1, UUID.class), rs.getBoolean(2)) : null;
            }
        }
    }

    private static void audit(Connection c, UUID adminId, String action) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO admin_audit_log (admin_user_id, action, details) VALUES (?, ?, '{"via":"cli"}'::jsonb)""")) {
            ps.setObject(1, adminId);
            ps.setString(2, action);
            ps.executeUpdate();
        }
    }

    private static int update(Connection c, String sql, UUID id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, id);
            return ps.executeUpdate();
        }
    }

    private static String normalize(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    private static String val(Map<String, String> env, String k) {
        String v = env.get(k);
        return v == null ? "" : v.trim();
    }
}
