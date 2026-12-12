package tcm.core;

import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import javax.crypto.SecretKey;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class TokenService {
    private final SecretKey key;
    private final Duration life;

    TokenService(@Value("${tcm.jwt-secret}") String secret, @Value("${tcm.token-minutes}") long minutes) {
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8)); // 少於 32 bytes 啟動即失敗
        this.life = Duration.ofMinutes(minutes);
    }

    public String issue(long userId) {
        Instant now = Instant.now();
        return Jwts.builder().subject(String.valueOf(userId))
                .issuedAt(Date.from(now)).expiration(Date.from(now.plus(life)))
                .signWith(key).compact();
    }

    public Optional<Long> verify(String token) {
        try {
            return Optional.of(Long.parseLong(
                    Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload().getSubject()));
        } catch (JwtException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
