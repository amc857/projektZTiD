package com.projektzitd.totp;

import com.projektzitd.auth.AuthResponse;
import com.projektzitd.auth.JwtPort;
import com.projektzitd.user.User;
import com.projektzitd.user.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.http.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.Map;

@RestController
@RequestMapping("/api/totp")
@RequiredArgsConstructor
public class TotpController {

    private final TotpService totpService;
    private final UserService userService;
    private final JwtPort jwtPort;

    @GetMapping("/setup")
    public ResponseEntity<?> setup(Principal principal) {
        String username = principal.getName();
        if (userService.getByUsername(username).isTotpEnabled()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", "TOTP already enabled"));
        }
        String secret = totpService.generateAndStoreSecret(username);
        String uri = totpService.buildOtpauthUri(username, secret);
        return ResponseEntity.ok(Map.of("secret", secret, "otpauthUri", uri));
    }

    record CodeRequest(String code) {}

    @PostMapping("/enable")
    public ResponseEntity<String> enable(@RequestBody CodeRequest req, Principal principal) {
        String username = principal.getName();
        if (totpService.isLocked(username)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body("Zbyt wiele nieudanych prób. Spróbuj ponownie za kilka minut.");
        }
        boolean ok = totpService.enable(username, req.code());
        if (!ok) {
            if (totpService.isLocked(username)) {
                return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                        .body("Zbyt wiele nieudanych prób. Spróbuj ponownie za kilka minut.");
            }
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Invalid TOTP code");
        }
        return ResponseEntity.ok("TOTP enabled");
    }

    @PostMapping("/verify")
    public ResponseEntity<AuthResponse> verify(@RequestBody CodeRequest req,
                                               HttpServletRequest httpRequest) {
        HttpSession session = httpRequest.getSession(false);
        if (session == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new AuthResponse(false, true, "No active session", null));
        }

        String pendingUser = (String) session.getAttribute("TOTP_PENDING");
        if (pendingUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new AuthResponse(false, true, "No pending TOTP verification", null));
        }

        if (totpService.isLocked(pendingUser)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(new AuthResponse(false, true, "Too many attempts, try again later", null));
        }

        boolean ok = totpService.verifyCode(pendingUser, req.code());
        if (!ok) {
            if (totpService.isLocked(pendingUser)) {
                return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                        .body(new AuthResponse(false, true, "Too many attempts, try again later", null));
            }
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new AuthResponse(false, true, "Invalid TOTP code", null));
        }

        session.removeAttribute("TOTP_PENDING");

        User user = userService.getByUsername(pendingUser);
        UserDetails userDetails = userService.loadUserByUsername(pendingUser);
        Authentication auth = new UsernamePasswordAuthenticationToken(
                userDetails, null, userDetails.getAuthorities());
        SecurityContextHolder.getContext().setAuthentication(auth);
        session.setAttribute(
                HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                SecurityContextHolder.getContext());

        String token = jwtPort.generateToken(pendingUser);
        return ResponseEntity.ok(new AuthResponse(true, false, "Login successful", token, user.getRole()));
    }

    @PostMapping("/disable")
    public ResponseEntity<String> disable(@RequestBody CodeRequest req, Principal principal) {
        String username = principal.getName();
        if (totpService.isLocked(username)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body("Zbyt wiele nieudanych prób. Spróbuj ponownie za kilka minut.");
        }
        boolean ok = totpService.disable(username, req.code());
        if (!ok) {
            if (totpService.isLocked(username)) {
                return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                        .body("Zbyt wiele nieudanych prób. Spróbuj ponownie za kilka minut.");
            }
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Invalid TOTP code or TOTP not enabled");
        }
        return ResponseEntity.ok("TOTP disabled");
    }

    @GetMapping("/status")
    public ResponseEntity<?> status(Principal principal) {
        User user = userService.getByUsername(principal.getName());
        return ResponseEntity.ok(Map.of("totpEnabled", user.isTotpEnabled()));
    }
}
