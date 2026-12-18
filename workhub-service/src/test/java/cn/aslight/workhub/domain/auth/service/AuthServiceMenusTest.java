package cn.aslight.workhub.domain.auth.service;

import cn.aslight.workhub.model.auth.LoginRequest;
import cn.aslight.workhub.model.auth.LoginResponse;
import cn.aslight.workhub.model.auth.MenuNodeResponse;
import cn.aslight.workhub.model.auth.UserProfileResponse;
import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.security.JwtTokenService;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.auth.AuthService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.system.PermissionManagementService;
import cn.aslight.workhub.service.system.SystemAuditService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** REQ-7d8d38e3 T-03：登录与 /auth/me 响应带上侧边栏菜单树，菜单节点各只读取一次。 */
class AuthServiceMenusTest {
    private final SysUserMapper userMapper = mock(SysUserMapper.class);
    private final PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
    private final JwtTokenService jwtTokenService = mock(JwtTokenService.class);
    private final PermissionContextService permissionContextService = mock(PermissionContextService.class);
    private final PermissionManagementService permissionManagementService = mock(PermissionManagementService.class);
    private final SysUserEntity user = new SysUserEntity();
    private AuthService service;

    @BeforeEach
    void setUp() {
        service = new AuthService(passwordEncoder, jwtTokenService, userMapper, permissionContextService,
                mock(SystemAuditService.class), mock(AttachmentService.class), permissionManagementService);
        user.setId(3L);
        user.setUserName("alice");
        user.setDisplayName("Alice");
        user.setStatus("ACTIVE");
        user.setDeleted(false);
        user.setPasswordHash("hash");
        when(userMapper.findByUserName("alice")).thenReturn(user);
        when(passwordEncoder.matches("pw", "hash")).thenReturn(true);
        when(jwtTokenService.generateToken("alice")).thenReturn("token");
        when(permissionContextService.requireActiveUser("alice")).thenReturn(user);
        when(permissionContextService.roleCodes(3L)).thenReturn(List.of("DEV"));
    }

    @Test
    void loginAndProfileCarryTheMenuTreeBuiltFromTheGrantedCodes() {
        when(permissionContextService.permissionCodes(3L)).thenReturn(List.of("dashboard:view"));
        List<MenuNodeResponse> menus = List.of(new MenuNodeResponse("dashboard:view", "工作台", "/dashboard", List.of()));
        when(permissionManagementService.userMenus(any())).thenReturn(menus);

        LoginResponse login = service.login(loginRequest(), "127.0.0.1", "junit");
        UserProfileResponse profile = service.currentUser("alice");

        assertEquals(menus, login.menus());
        assertEquals(List.of("dashboard:view"), login.permissions());
        assertEquals(menus, profile.menus());
        verify(permissionManagementService, times(2)).userMenus(List.of("dashboard:view"));
        verify(permissionManagementService, times(2)).userMenus(any());
        verify(permissionContextService, times(2)).permissionCodes(3L);
    }

    @Test
    void menusAreAnEmptyListWhenTheUserHasNoMenu() {
        when(permissionContextService.permissionCodes(3L)).thenReturn(List.of("work-item:manage"));
        when(permissionManagementService.userMenus(List.of("work-item:manage"))).thenReturn(List.of());

        assertEquals(List.of(), service.login(loginRequest(), "127.0.0.1", "junit").menus());
        assertEquals(List.of(), service.currentUser("alice").menus());
    }

    private static LoginRequest loginRequest() {
        LoginRequest request = new LoginRequest();
        request.setUsername("alice");
        request.setPassword("pw");
        return request;
    }
}
