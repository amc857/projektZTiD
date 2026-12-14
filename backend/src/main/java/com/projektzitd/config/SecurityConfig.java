package com.projektzitd.config;

import com.projektzitd.auth.JwtAuthenticationFilter;
import com.projektzitd.user.User;
import com.projektzitd.user.UserService;
import com.projektzitd.oauth.GithubOAuth2UserService;
import com.projektzitd.oauth.GoogleOidcUserService;
import com.projektzitd.oauth.StateBoundAuthorizationRequestRepository;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final UserService userService;
    private final PasswordEncoder passwordEncoder; // injected from PasswordEncoderConfig — no cycle
    private final GithubOAuth2UserService githubOAuth2UserService;
    private final GoogleOidcUserService googleOidcUserService;
    private final JwtAuthenticationFilter jwtAuthenticationFilter;

    @Value("${app.frontend.url}")
    private String frontendUrl;

    @Bean
    public DaoAuthenticationProvider authenticationProvider() {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider();
        provider.setUserDetailsService(userService);
        provider.setPasswordEncoder(passwordEncoder);
        return provider;
    }

    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration config)
            throws Exception {
        return config.getAuthenticationManager();
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
            .csrf(csrf -> csrf.disable())
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(HttpMethod.POST, "/api/auth/register", "/api/auth/login").permitAll()
                .requestMatchers("/h2-console/**").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/totp/verify").permitAll()
                .requestMatchers("/api/admin/**", "/api/auth/admin/**", "/api/auth/users/**", "/api/files/admin/**", "/api/files/all").hasRole("ADMIN")
                .anyRequest().authenticated()
            )

            // Login via GitHub (OAuth 2.0) and Google (OpenID Connect)
            .oauth2Login(oauth -> oauth
                // Login start (/oauth2/authorization/*): the pending request (state) is kept
                // in our own store bound to a nonce cookie, because the session cookie is
                // SameSite=Strict and is not sent back from github.com / google.com
                .authorizationEndpoint(ae -> ae
                    .authorizationRequestRepository(new StateBoundAuthorizationRequestRepository()))
                // Provider user data → local User account
                .userInfoEndpoint(ui -> ui
                    .userService(githubOAuth2UserService)    // GitHub (OAuth 2.0)
                    .oidcUserService(googleOidcUserService)) // Google (OpenID Connect)
                // After success: if 2FA is enabled, ask for the TOTP code first, otherwise go to /files
                .successHandler((request, response, authentication) -> {
                    User user = userService.getByUsername(authentication.getName());
                    if (user.isTotpEnabled()) {
                        SecurityContextHolder.clearContext();
                        HttpSession session = request.getSession(true);
                        session.removeAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
                        session.setAttribute("TOTP_PENDING", user.getUsername());
                        response.sendRedirect(frontendUrl + "/login?totp=1");
                    } else {
                        response.sendRedirect(frontendUrl + "/files");
                    }
                })
                .failureUrl(frontendUrl + "/login?error=github")      // after failure (GitHub and Google)
            )

            // REST API: answer 401 instead of redirecting unauthenticated requests
            // (oauth2Login would otherwise redirect them to the OAuth login page)
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
          
            // Allow H2 console frames in dev
            .headers(headers -> headers.frameOptions(fo -> fo.sameOrigin()))
            .authenticationProvider(authenticationProvider())
            .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }
}
