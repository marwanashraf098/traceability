package com.traceability.admin;

import com.yubico.webauthn.CredentialRepository;
import com.yubico.webauthn.RegisteredCredential;
import com.yubico.webauthn.data.AuthenticatorTransport;
import com.yubico.webauthn.data.ByteArray;
import com.yubico.webauthn.data.PublicKeyCredentialDescriptor;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Yubico's {@link CredentialRepository} over {@code admin_webauthn_credentials}. Username = the admin's email; user
 * handle = {@code admin_users.webauthn_user_handle}. Removed passkeys and disabled admins are invisible here, so they
 * can never be used to sign in.
 */
class AdminCredentialRepository implements CredentialRepository {

    private final AdminDb db;

    AdminCredentialRepository(AdminDb db) {
        this.db = db;
    }

    @Override
    public Set<PublicKeyCredentialDescriptor> getCredentialIdsForUsername(String username) {
        return new HashSet<>(db.jdbc().query("""
                SELECT c.credential_id, c.transports
                  FROM admin_webauthn_credentials c JOIN admin_users u ON u.id = c.admin_user_id
                 WHERE u.email = ? AND u.disabled_at IS NULL AND c.removed_at IS NULL""",
                (rs, i) -> PublicKeyCredentialDescriptor.builder()
                        .id(new ByteArray(rs.getBytes(1)))
                        .transports(transports(rs))
                        .build(),
                username));
    }

    @Override
    public Optional<ByteArray> getUserHandleForUsername(String username) {
        List<byte[]> v = db.jdbc().query(
                "SELECT webauthn_user_handle FROM admin_users WHERE email = ? AND disabled_at IS NULL",
                (rs, i) -> rs.getBytes(1), username);
        return v.isEmpty() ? Optional.empty() : Optional.of(new ByteArray(v.get(0)));
    }

    @Override
    public Optional<String> getUsernameForUserHandle(ByteArray userHandle) {
        List<String> v = db.jdbc().queryForList(
                "SELECT email FROM admin_users WHERE webauthn_user_handle = ? AND disabled_at IS NULL",
                String.class, (Object) userHandle.getBytes());
        return v.isEmpty() ? Optional.empty() : Optional.of(v.get(0));
    }

    @Override
    public Optional<RegisteredCredential> lookup(ByteArray credentialId, ByteArray userHandle) {
        List<RegisteredCredential> v = db.jdbc().query("""
                SELECT c.credential_id, u.webauthn_user_handle, c.public_key_cose, c.sign_count
                  FROM admin_webauthn_credentials c JOIN admin_users u ON u.id = c.admin_user_id
                 WHERE c.credential_id = ? AND u.webauthn_user_handle = ?
                   AND c.removed_at IS NULL AND u.disabled_at IS NULL""",
                (rs, i) -> registered(rs), credentialId.getBytes(), userHandle.getBytes());
        return v.isEmpty() ? Optional.empty() : Optional.of(v.get(0));
    }

    @Override
    public Set<RegisteredCredential> lookupAll(ByteArray credentialId) {
        // Every row ever registered with this id (removed included): Yubico uses it to refuse registering an id that
        // already exists — the UNIQUE index refuses it too.
        return new HashSet<>(db.jdbc().query("""
                SELECT c.credential_id, u.webauthn_user_handle, c.public_key_cose, c.sign_count
                  FROM admin_webauthn_credentials c JOIN admin_users u ON u.id = c.admin_user_id
                 WHERE c.credential_id = ?""",
                (rs, i) -> registered(rs), (Object) credentialId.getBytes()));
    }

    private static RegisteredCredential registered(ResultSet rs) throws SQLException {
        return RegisteredCredential.builder()
                .credentialId(new ByteArray(rs.getBytes(1)))
                .userHandle(new ByteArray(rs.getBytes(2)))
                .publicKeyCose(new ByteArray(rs.getBytes(3)))
                .signatureCount(rs.getLong(4))
                .build();
    }

    private static Set<AuthenticatorTransport> transports(ResultSet rs) throws SQLException {
        Set<AuthenticatorTransport> out = new HashSet<>();
        Array a = rs.getArray(2);
        if (a == null) return out;
        for (Object o : (Object[]) a.getArray()) out.add(AuthenticatorTransport.of(String.valueOf(o)));
        return out;
    }
}
