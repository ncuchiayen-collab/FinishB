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
                        // 僅 tcm.dev-login=true 時有對應的端點，預設不存在
                        .requestMatchers("/api/v1/auth/dev-login", "/api/v1/auth/dev-users").permitAll()
                        .requestMatchers("/api/v1/auth/me").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/v1/users").authenticated()
                        .requestMatchers("/api/v1/users/**").hasRole("ADMIN")
                        // 備藥與叫貨（spec-040）
                        .requestMatchers(HttpMethod.GET, "/api/v1/reorder-suggestions").authenticated()
                        .requestMatchers(HttpMethod.PUT, "/api/v1/par-policies").hasAnyRole("MANAGER", "ASSISTANT")
                        .requestMatchers("/api/v1/reorder-marks", "/api/v1/reorder-marks/**")
                            .hasAnyRole("DISPENSER", "PHARMACIST", "MANAGER", "ASSISTANT")
                        .requestMatchers(HttpMethod.POST, "/api/v1/batches/*/correct").hasRole("PHARMACIST")
                        .requestMatchers("/api/v1/restock", "/api/v1/restock-claims", "/api/v1/restock-claims/**",
                                "/api/v1/stocktakes", "/api/v1/stocktakes/**")
                            .hasAnyRole("DISPENSER", "PHARMACIST")
                        .requestMatchers(HttpMethod.GET, "/api/v1/params").authenticated()
                        .requestMatchers(HttpMethod.PUT, "/api/v1/params/*").hasRole("MANAGER")
                        .requestMatchers(HttpMethod.GET, "/api/v1/stock", "/api/v1/movements").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/v1/disposals").hasAnyRole("DISPENSER", "PHARMACIST")
                        .requestMatchers(HttpMethod.POST, "/api/v1/movements/receive")
                            .hasAnyRole("DISPENSER", "PHARMACIST", "ASSISTANT")
                        // 沖銷的「自己當日／他人」細則由 StockService 判斷
                        .requestMatchers(HttpMethod.POST, "/api/v1/movements/*/reverse")
                            .hasAnyRole("DISPENSER", "PHARMACIST", "ASSISTANT")
                        .requestMatchers(HttpMethod.POST, "/api/v1/movements/**")
                            .hasAnyRole("DISPENSER", "PHARMACIST")
                        // 主資料（spec-020）：查詢開放登入者；確認、撤回、停用啟用僅藥師
                        .requestMatchers(HttpMethod.GET, "/api/v1/items", "/api/v1/items/zhuyin",
                                "/api/v1/manufacturers", "/api/v1/products", "/api/v1/locations").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/v1/products/confirm", "/api/v1/products/*/revoke",
                                "/api/v1/*/*/deactivate", "/api/v1/*/*/activate").hasRole("PHARMACIST")
                        .requestMatchers(HttpMethod.POST, "/api/v1/items", "/api/v1/manufacturers",
                                "/api/v1/products", "/api/v1/imports").hasAnyRole("DISPENSER", "PHARMACIST")
                        .requestMatchers(HttpMethod.PUT, "/api/v1/items/*").hasAnyRole("DISPENSER", "PHARMACIST")
                        .requestMatchers(HttpMethod.PUT, "/api/v1/item-limits")
                            .hasAnyRole("PHARMACIST", "MANAGER", "ASSISTANT")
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
