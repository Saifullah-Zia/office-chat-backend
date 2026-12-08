package com.officechat.office_chat_backend.auth;

import com.officechat.office_chat_backend.IntegrationTestBase;
import com.officechat.office_chat_backend.user.Role;
import com.officechat.office_chat_backend.user.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Sign-in, wrong passwords, two-step verification, and what a token does and doesn't open. */
class AuthFlowTest extends IntegrationTestBase {

    private static final String PW = "Correct-Horse-9";

    @Autowired TwoFactorService twoFactor;

    /** The code an authenticator app would show right now. */
    private static String currentCode(String secret) {
        return Totp.generate(Totp.base32Decode(secret), System.currentTimeMillis() / 1000 / 30);
    }

    private String loginBody(User u, String password) {
        return "{\"email\":\"" + u.getEmail() + "\",\"password\":\"" + password + "\"}";
    }

    @Test
    void rightPasswordGivesAWorkingToken() throws Exception {
        User u = newUser("Login Ok", PW, Role.EMPLOYEE);
        var r = postJson("/api/auth/login", null, loginBody(u, PW)).andExpect(status().isOk());
        String token = json(r, "$.token");
        assertNotNull(token);
        assertEquals(Boolean.FALSE, json(r, "$.mfaRequired"));
        getAs("/api/conversations", token).andExpect(status().isOk());
    }

    @Test
    void emailIsCaseAndSpaceInsensitive() throws Exception {
        User u = newUser("Login Case", PW, Role.EMPLOYEE);
        postJson("/api/auth/login", null,
                "{\"email\":\"  " + u.getEmail().toUpperCase() + " \",\"password\":\"" + PW + "\"}")
                .andExpect(status().isOk());
    }

    @Test
    void wrongPasswordIsRefusedWithoutAToken() throws Exception {
        User u = newUser("Login Bad", PW, Role.EMPLOYEE);
        var r = postJson("/api/auth/login", null, loginBody(u, "nope-nope-1")).andExpect(status().isUnauthorized());
        assertFalse(r.andReturn().getResponse().getContentAsString().contains("\"token\":\"ey"));
    }

    @Test
    void deactivatedAccountCannotSignIn() throws Exception {
        User u = newUser("Login Off", PW, Role.EMPLOYEE);
        u.setActive(false);
        users.save(u);
        var status = postJson("/api/auth/login", null, loginBody(u, PW)).andReturn().getResponse().getStatus();
        assertTrue(status == 401 || status == 403, "got " + status);
    }

    @Test
    void tooManyWrongPasswordsAreBlocked() throws Exception {
        User u = newUser("Login Brute", PW, Role.EMPLOYEE);
        for (int i = 0; i < 10; i++) postJson("/api/auth/login", null, loginBody(u, "wrong-" + i));
        // Even the right password waits now: guessing can't continue.
        postJson("/api/auth/login", null, loginBody(u, PW)).andExpect(status().isTooManyRequests());
    }

    @Test
    void noTokenOrAFakeOneOpensNothing() throws Exception {
        getAs("/api/conversations", null).andExpect(result ->
                assertTrue(result.getResponse().getStatus() == 401 || result.getResponse().getStatus() == 403));
        getAs("/api/conversations", "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.forged").andExpect(result ->
                assertTrue(result.getResponse().getStatus() == 401 || result.getResponse().getStatus() == 403));
    }

    @Test
    void employeeCannotUseAdminEndpoints() throws Exception {
        User u = newUser("Not Admin", PW, Role.EMPLOYEE);
        getAs("/api/admin/hosting-cost", login(u, PW)).andExpect(status().isForbidden());
        postJson("/api/admin/backups/check", login(u, PW), "{}").andExpect(status().isForbidden());
    }

    @Test
    void twoStepVerification() throws Exception {
        User u = newUser("Two Step", PW, Role.EMPLOYEE);
        String secret = twoFactor.beginSetup(u.getId()).get("secret");
        List<String> recovery = twoFactor.confirmSetup(u.getId(), currentCode(secret));
        assertEquals(10, recovery.size());

        // Password alone: no session token, only the short-lived "now enter the code" token.
        var step1 = postJson("/api/auth/login", null, loginBody(u, PW)).andExpect(status().isOk());
        assertEquals(Boolean.TRUE, json(step1, "$.mfaRequired"));
        assertNull(json(step1, "$.token"));
        String mfaToken = json(step1, "$.mfaToken");

        // That token is not a session: it opens nothing.
        getAs("/api/conversations", mfaToken).andExpect(result ->
                assertTrue(result.getResponse().getStatus() == 401 || result.getResponse().getStatus() == 403));

        // Wrong code: refused.
        postJson("/api/auth/login/verify", null, "{\"mfaToken\":\"" + mfaToken + "\",\"code\":\"000000\"}")
                .andExpect(status().isUnauthorized());

        // A recovery code works once, and only once.
        String rc = recovery.get(0);
        var ok = postJson("/api/auth/login/verify", null, "{\"mfaToken\":\"" + mfaToken + "\",\"code\":\"" + rc + "\"}")
                .andExpect(status().isOk());
        getAs("/api/conversations", (String) json(ok, "$.token")).andExpect(status().isOk());
        postJson("/api/auth/login/verify", null, "{\"mfaToken\":\"" + mfaToken + "\",\"code\":\"" + rc + "\"}")
                .andExpect(status().isUnauthorized());
    }

    @Test
    void twoStepCodeCannotBeReplayed() throws Exception {
        User u = newUser("Replay", PW, Role.EMPLOYEE);
        String secret = twoFactor.beginSetup(u.getId()).get("secret");
        twoFactor.confirmSetup(u.getId(), currentCode(secret));
        // The code used to switch it on was "spent"; the same code can't sign in.
        String mfa = json(postJson("/api/auth/login", null, loginBody(u, PW)), "$.mfaToken");
        postJson("/api/auth/login/verify", null, "{\"mfaToken\":\"" + mfa + "\",\"code\":\"" + currentCode(secret) + "\"}")
                .andExpect(status().isUnauthorized());
    }
}
