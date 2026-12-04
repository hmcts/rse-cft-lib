package uk.gov.hmcts.rse.ccd.lib;

import java.util.Map;

/**
 * The IDAM users and client the wa and hmc features act as. With the IDAM simulator cftlib creates the users itself,
 * under fixed names. With AAT's IDAM they have to exist already, and the build says who they are.
 */
public final class SystemUsers {

    public record Credentials(String username, String password) {
    // These hold real passwords and client secrets, which must not reach a log line or an exception message.
    @Override
    public String toString() {
        return "Credentials[username=" + username + ", password=****]";
    }
    }

    static final Credentials LOCAL_WA = new Credentials("wa-system-user@cftlib.local", "password");
    static final Credentials LOCAL_HMC = new Credentials("hmc-system-user@cftlib.local", "password");
    // The defaults of the WA services own configuration, which the simulator accepts.
    static final Credentials LOCAL_WA_CLIENT = new Credentials("wa", "something");
    // The client the simulator accepts, which the HMI stand-in signs in with.
    static final Credentials LOCAL_HMC_CLIENT = new Credentials("hmi", "hmi");

    private SystemUsers() {
    }

    public static boolean localAuth(Map<String, String> env) {
        return "localAuth".equals(env.get("RSE_LIB_AUTH-MODE"));
    }

    public static Credentials wa(Map<String, String> env) {
        return resolve(env, "wa", "RSE_LIB_WA_SYSTEM_USERNAME", "RSE_LIB_WA_SYSTEM_PASSWORD", LOCAL_WA);
    }

    /**
     * The IDAM client, id and secret, the WA services sign their system user in with.
     */
    public static Credentials waClient(Map<String, String> env) {
        return resolve(env, "wa", "RSE_LIB_WA_IDAM_CLIENT_ID", "RSE_LIB_WA_IDAM_CLIENT_SECRET", LOCAL_WA_CLIENT);
    }

    public static Credentials hmc(Map<String, String> env) {
        return resolve(env, "hmc", "RSE_LIB_HMC_SYSTEM_USERNAME", "RSE_LIB_HMC_SYSTEM_PASSWORD", LOCAL_HMC);
    }

    /**
     * The IDAM client, id and secret, that signs the hmc system user in to look up its id and to call the inbound
     * adapter.
     */
    public static Credentials hmcClient(Map<String, String> env) {
        return resolve(env, "hmc", "RSE_LIB_HMC_IDAM_CLIENT_ID", "RSE_LIB_HMC_IDAM_CLIENT_SECRET",
            LOCAL_HMC_CLIENT);
    }

    /**
     * The one time password secret the inbound adapter leases its service token with, which cftlib uses to lease the
     * token HMI's gateway would present. Null with the simulator, whose service auth accepts a dummy token.
     */
    public static String hmiInboundAdapterS2sSecret(Map<String, String> env) {
        if (localAuth(env)) {
            return null;
        }
        var secret = env.get("IDAM_KEY_HMI_INBOUND_ADAPTER");
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("The hmc feature needs IDAM_KEY_HMI_INBOUND_ADAPTER, the inbound "
                + "adapter's service auth secret, with authMode = AuthMode.AAT.");
        }
        return secret.trim();
    }

    /**
     * The service auth provider the inbound adapter's service token is leased from. Null with the simulator.
     */
    public static String s2sUrl(Map<String, String> env) {
        if (localAuth(env)) {
            return null;
        }
        var url = System.getProperty("S2S_URL", env.get("S2S_URL"));
        if (url == null || url.isBlank()) {
            throw new IllegalStateException("The hmc feature needs S2S_URL, the service auth provider to lease the "
                + "inbound adapter's service token from, with authMode = AuthMode.AAT.");
        }
        return url.trim();
    }

    /**
     * The service auth secrets of the feature's in-JVM services, which with the simulator's service auth are
     * whatever their defaults are, but with AAT's have to be the services' real ones.
     */
    public static void requireS2sSecrets(Map<String, String> env, String feature, String... variables) {
        if (localAuth(env)) {
            return;
        }
        var missing = java.util.Arrays.stream(variables)
            .filter(v -> env.get(v) == null || env.get(v).isBlank())
            .toList();
        if (!missing.isEmpty()) {
            throw new IllegalStateException("The " + feature + " feature needs " + String.join(", ", missing)
                + " with authMode = AuthMode.AAT, as the service auth secrets of the services it runs.");
        }
    }

    private static Credentials resolve(Map<String, String> env, String feature, String usernameVariable,
                                       String passwordVariable, Credentials local) {
        if (localAuth(env)) {
            return local;
        }
        var username = env.get(usernameVariable);
        var password = env.get(passwordVariable);
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            throw new IllegalStateException("The " + feature + " feature needs " + usernameVariable + " and "
                + passwordVariable + " with authMode = AuthMode.AAT, as an AAT IDAM account it can sign in as.");
        }
        return new Credentials(username.trim(), password);
    }
}
