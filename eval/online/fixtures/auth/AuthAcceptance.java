public final class AuthAcceptance {
    private static void check(String token, boolean expected) {
        if (TokenClient.canSignIn(token) != expected) throw new AssertionError("token contract violated");
    }
    public static void main(String[] args) {
        check("usr-a", true); check("usr-user42", true); check("usr-用户", true); check("usr- ", true);
        check(null, false); check("", false); check("adm-a", false); check("usr-", false); check(" usr-a", false);
        System.out.println("COMPLETE " + args[0]);
    }
}
