package tcm.core;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration
class SecurityConfig {

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /** 權限依 spec-010 §1。未列出的路徑一律拒絕。 */
    @Bean
    SecurityFilterChain chain(HttpSecurity http, TokenService tokens, UserService users) throws Exception {
        return http
                .csrf(c -> c.disable()) // 只用 Authorization 標頭，不用 cookie
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(e -> e.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .authorizeHttpRequests(a -> a
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers("/actuator/health", "/api/v1/auth/login").permitAll()
                        .requestMatchers("/api/v1/auth/me").authenticated()
                        .requestMatchers("/api/v1/users/**").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.GET, "/api/v1/params").authenticated()
                        .requestMatchers(HttpMethod.PUT, "/api/v1/params/*").hasRole("MANAGER")
                        .requestMatchers(HttpMethod.POST, "/api/v1/movements/receive")
                            .hasAnyRole("DISPENSER", "PHARMACIST", "ASSISTANT")
                        // 沖銷的「自己當日／他人」細則於 E2 服務層判斷
                        .requestMatchers(HttpMethod.POST, "/api/v1/movements/*/reverse")
                            .hasAnyRole("DISPENSER", "PHARMACIST", "ASSISTANT")
                        .requestMatchers(HttpMethod.POST, "/api/v1/movements/**")
                            .hasAnyRole("DISPENSER", "PHARMACIST")
                        .anyRequest().denyAll())
                .addFilterBefore(bearerFilter(tokens, users), UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    private OncePerRequestFilter bearerFilter(TokenService tokens, UserService users) {
        return new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                    throws ServletException, IOException {
                String header = request.getHeader("Authorization");
                if (header != null && header.startsWith("Bearer ")) {
                    tokens.verify(header.substring(7)).flatMap(users::findActive).ifPresent(user ->
                            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                                    user, null,
                                    user.roles().stream().map(r -> new SimpleGrantedAuthority("ROLE_" + r)).toList())));
                }
                chain.doFilter(request, response);
            }
        };
    }
}
