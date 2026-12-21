package com.hotel.backend;

import com.hotel.backend.config.JwtTokenProvider;
import com.hotel.backend.dto.AuthResponse;
import com.hotel.backend.dto.LoginRequest;
import com.hotel.backend.dto.RegisterRequest;
import com.hotel.backend.models.User;
import com.hotel.backend.repositories.RoleRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.services.AuthService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthLoginGreetingTest {

    @Mock
    private AuthenticationManager authenticationManager;

    @Mock
    private UserRepository userRepository;

    @Mock
    private RoleRepository roleRepository;

    @Mock
    private MongoTemplate mongoTemplate;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private JwtTokenProvider tokenProvider;

    @InjectMocks
    private AuthService authService;

    private void stubSuccessfulAuth() {
        Authentication auth = mock(Authentication.class);
        when(authenticationManager.authenticate(any(UsernamePasswordAuthenticationToken.class)))
                .thenReturn(auth);
        when(tokenProvider.generateToken(auth)).thenReturn("jwt-token");
    }

    @Test
    void register_persistsLoginCountOneAndReturnsNonReturning() {
        RegisterRequest req = new RegisterRequest();
        req.setUsername("newguest");
        req.setEmail("newguest@example.com");
        req.setPassword("secret123");
        req.setFullName("Nguyễn Văn Mới");

        when(userRepository.existsByUsername("newguest")).thenReturn(false);
        when(userRepository.existsByEmail("newguest@example.com")).thenReturn(false);
        when(passwordEncoder.encode("secret123")).thenReturn("encoded");
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(roleRepository.findById("ROLE_USER")).thenReturn(Optional.empty());
        stubSuccessfulAuth();

        AuthResponse res = authService.register(req);

        ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
        verify(userRepository).save(captor.capture());
        assertThat(captor.getValue().getLoginCount()).isEqualTo(1);
        assertThat(res.getLoginCount()).isEqualTo(1);
        assertThat(res.isReturningLogin()).isFalse();
    }

    @Test
    void login_firstTimeUserSetsLoginCountOneAndReturnsNonReturning() {
        User user = User.builder()
                .id("u-1")
                .username("firstguest")
                .password("encoded")
                .fullName("Trần Thị Một")
                .name("Trần Thị Một")
                .roleId("ROLE_USER")
                .roles(Set.of("ROLE_USER"))
                .status("active")
                .active(true)
                .loginCount(null)
                .lastLogin(null)
                .build();

        LoginRequest req = new LoginRequest();
        req.setUsernameOrEmail("firstguest");
        req.setPassword("secret123");

        when(userRepository.findByUsernameOrEmail("firstguest", "firstguest"))
                .thenReturn(Optional.of(user));
        when(passwordEncoder.matches("secret123", "encoded")).thenReturn(true);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(roleRepository.findById("ROLE_USER")).thenReturn(Optional.empty());
        stubSuccessfulAuth();

        AuthResponse res = authService.login(req);

        assertThat(user.getLoginCount()).isEqualTo(1);
        assertThat(user.getLastLogin()).isNotBlank();
        assertThat(res.getLoginCount()).isEqualTo(1);
        assertThat(res.isReturningLogin()).isFalse();
    }

    @Test
    void login_secondTimeUserIncrementsLoginCountAndReturnsReturning() {
        User user = User.builder()
                .id("u-2")
                .username("returnguest")
                .password("encoded")
                .fullName("Lê Văn Hai")
                .name("Lê Văn Hai")
                .roleId("ROLE_USER")
                .roles(Set.of("ROLE_USER"))
                .status("active")
                .active(true)
                .loginCount(1)
                .lastLogin("20/12/2026 09:00")
                .build();

        LoginRequest req = new LoginRequest();
        req.setUsernameOrEmail("returnguest");
        req.setPassword("secret123");

        when(userRepository.findByUsernameOrEmail("returnguest", "returnguest"))
                .thenReturn(Optional.of(user));
        when(passwordEncoder.matches("secret123", "encoded")).thenReturn(true);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(roleRepository.findById("ROLE_USER")).thenReturn(Optional.empty());
        stubSuccessfulAuth();

        AuthResponse res = authService.login(req);

        assertThat(user.getLoginCount()).isEqualTo(2);
        assertThat(res.getLoginCount()).isEqualTo(2);
        assertThat(res.isReturningLogin()).isTrue();
    }

    @Test
    void login_legacyUserWithLastLoginButNullCountTreatedAsReturning() {
        User user = User.builder()
                .id("u-3")
                .username("legacyguest")
                .password("encoded")
                .fullName("Phạm Thị Cũ")
                .name("Phạm Thị Cũ")
                .roleId("ROLE_USER")
                .roles(Set.of("ROLE_USER"))
                .status("active")
                .active(true)
                .loginCount(null)
                .lastLogin("20/12/2026 10:00")
                .build();

        LoginRequest req = new LoginRequest();
        req.setUsernameOrEmail("legacyguest");
        req.setPassword("secret123");

        when(userRepository.findByUsernameOrEmail("legacyguest", "legacyguest"))
                .thenReturn(Optional.of(user));
        when(passwordEncoder.matches("secret123", "encoded")).thenReturn(true);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(roleRepository.findById("ROLE_USER")).thenReturn(Optional.empty());
        stubSuccessfulAuth();

        AuthResponse res = authService.login(req);

        assertThat(user.getLoginCount()).isEqualTo(2);
        assertThat(res.getLoginCount()).isEqualTo(2);
        assertThat(res.isReturningLogin()).isTrue();
    }

    @Test
    void getCurrentUser_preservesReturningFlagWithoutSavingUser() {
        User firstSession = User.builder()
                .id("u-4")
                .username("session1")
                .fullName("Khách Một")
                .name("Khách Một")
                .roleId("ROLE_USER")
                .roles(Set.of("ROLE_USER"))
                .loginCount(1)
                .build();
        User returningSession = User.builder()
                .id("u-5")
                .username("session2")
                .fullName("Khách Hai")
                .name("Khách Hai")
                .roleId("ROLE_USER")
                .roles(Set.of("ROLE_USER"))
                .loginCount(2)
                .build();

        when(userRepository.findByUsername("session1")).thenReturn(Optional.of(firstSession));
        when(userRepository.findByUsername("session2")).thenReturn(Optional.of(returningSession));
        when(roleRepository.findById("ROLE_USER")).thenReturn(Optional.empty());

        AuthResponse firstRes = authService.getCurrentUser("session1");
        AuthResponse returningRes = authService.getCurrentUser("session2");

        assertThat(firstRes.getLoginCount()).isEqualTo(1);
        assertThat(firstRes.isReturningLogin()).isFalse();
        assertThat(returningRes.getLoginCount()).isEqualTo(2);
        assertThat(returningRes.isReturningLogin()).isTrue();
        verify(userRepository, never()).save(any(User.class));
    }
}
