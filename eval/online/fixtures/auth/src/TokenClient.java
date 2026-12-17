public final class TokenClient {
    public static boolean canSignIn(String token) { return AuthService.authenticateToken(token); }
}
