public final class AuthService {
    public static boolean authenticateToken(String token) {
        return token != null && token.startsWith("usr-");
    }
}
