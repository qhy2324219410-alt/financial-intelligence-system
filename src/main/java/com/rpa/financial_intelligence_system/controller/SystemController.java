package com.rpa.financial_intelligence_system.controller;

import com.rpa.financial_intelligence_system.common.ApiResponse;
import com.rpa.financial_intelligence_system.service.RedisSecurityService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 系统管理控制器：用户、角色、菜单和部门的增删改查。
 */
@Tag(name = "系统管理")
@RestController
@RequestMapping("/api/system")
public class SystemController {

    private static final Logger log = LoggerFactory.getLogger(SystemController.class);

    private final JdbcClient jdbc;
    private final PasswordEncoder encoder;
    private final RedisSecurityService redis;

    public SystemController(JdbcClient jdbc, PasswordEncoder encoder, RedisSecurityService redis) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.redis = redis;
    }

    /**
     * 用户新增/编辑表单。
     */
    record UserForm(@NotBlank String username, String password, @NotBlank String nickname, @Email String email,
                    String phone, Long departmentId, Boolean status, List<Long> roleIds) {
    }

    /**
     * 角色新增/编辑表单。
     */
    record RoleForm(@NotBlank String name, @NotBlank String code, String description, Boolean status,
                    List<Long> menuIds) {
    }

    /**
     * 菜单新增/编辑表单。
     */
    record MenuForm(Long parentId, @NotBlank String name, String path, String icon, String permission,
                    String type, Integer sortOrder, Boolean visible) {
    }

    /**
     * 部门新增/编辑表单。
     */
    record DeptForm(Long parentId, @NotBlank String name, String leader, String phone, Integer sortOrder,
                    Boolean status) {
    }

    /**
     * 查询用户列表（含部门、角色聚合信息与在线状态）。
     */
    @GetMapping("/users")
    @PreAuthorize("hasAuthority('system:user:list')")
    ApiResponse<?> users(@RequestParam(defaultValue = "") String keyword) {
        var rows = jdbc.sql("SELECT u.id,u.username,u.nickname,u.email,u.phone,u.department_id,"
                        + "d.name department_name,u.status,u.created_at,COALESCE(string_agg(r.name,','),'') role_names "
                        + "FROM sys_user u LEFT JOIN sys_department d ON d.id=u.department_id "
                        + "LEFT JOIN sys_user_role ur ON ur.user_id=u.id LEFT JOIN sys_role r ON r.id=ur.role_id "
                        + "WHERE (:k='' OR u.username ILIKE '%'||:k||'%' OR u.nickname ILIKE '%'||:k||'%') "
                        + "GROUP BY u.id,d.name ORDER BY u.id")
                .param("k", keyword).query().listOfRows();
        rows.forEach(x -> x.put("online", redis.online((String) x.get("username"))));
        return ApiResponse.ok(rows);
    }

    /**
     * 新增用户（密码 BCrypt 加密存储，默认启用）。
     */
    @PostMapping("/users")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    @Transactional
    ApiResponse<?> addUser(@Valid @RequestBody UserForm f) {
        if (f.password() == null || f.password().length() < 6) {
            throw new IllegalArgumentException("密码至少 6 位");
        }
        long id = jdbc.sql("INSERT INTO sys_user(username,password,nickname,email,phone,department_id,status) "
                        + "VALUES(:u,:p,:n,:e,:ph,:d,:s) RETURNING id")
                .param("u", f.username()).param("p", encoder.encode(f.password())).param("n", f.nickname())
                .param("e", f.email()).param("ph", f.phone()).param("d", f.departmentId())
                .param("s", f.status() == null || f.status()).query(Long.class).single();
        setUserRoles(id, f.roleIds());
        log.info("新增用户 id={} username={} departmentId={} roles={}",
                id, f.username(), f.departmentId(), f.roleIds());
        return ApiResponse.ok(Map.of("id", id));
    }

    /**
     * 编辑用户信息，密码非空时同步更新密码。
     */
    @PutMapping("/users/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    @Transactional
    ApiResponse<?> editUser(@PathVariable long id, @Valid @RequestBody UserForm f) {
        jdbc.sql("UPDATE sys_user SET username=:u,nickname=:n,email=:e,phone=:ph,department_id=:d,"
                        + "status=:s,updated_at=now() WHERE id=:id")
                .param("u", f.username()).param("n", f.nickname()).param("e", f.email()).param("ph", f.phone())
                .param("d", f.departmentId()).param("s", f.status() == null || f.status())
                .param("id", id).update();
        boolean passwordChanged = f.password() != null && !f.password().isBlank();
        if (passwordChanged) {
            jdbc.sql("UPDATE sys_user SET password=:p WHERE id=:id")
                    .param("p", encoder.encode(f.password())).param("id", id).update();
        }
        setUserRoles(id, f.roleIds());
        log.info("编辑用户 id={} username={} status={} passwordChanged={} roles={}",
                id, f.username(), f.status(), passwordChanged, f.roleIds());
        return ApiResponse.ok();
    }

    /**
     * 删除用户（内置管理员不可删除）。
     */
    @DeleteMapping("/users/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> delUser(@PathVariable long id) {
        if (id == 1) {
            throw new IllegalArgumentException("内置管理员不能删除");
        }
        jdbc.sql("DELETE FROM sys_user WHERE id=:id").param("id", id).update();
        log.info("删除用户 id={}", id);
        return ApiResponse.ok();
    }

    /**
     * 强制用户全部设备退出登录。
     */
    @Operation(summary = "强制用户全部设备退出")
    @PostMapping("/users/{id}/force-logout")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> forceLogout(@PathVariable long id) {
        String username = jdbc.sql("SELECT username FROM sys_user WHERE id=:id").param("id", id)
                .query(String.class).optional()
                .orElseThrow(() -> new IllegalArgumentException("用户不存在"));
        long sessions = redis.forceLogout(username);
        log.info("强制用户下线 userId={} username={} sessions={}", id, username, sessions);
        return ApiResponse.ok(Map.of("sessions", sessions));
    }

    /**
     * 重置用户角色关联。
     */
    private void setUserRoles(long id, List<Long> ids) {
        jdbc.sql("DELETE FROM sys_user_role WHERE user_id=:id").param("id", id).update();
        if (ids != null) {
            ids.forEach(r -> jdbc.sql("INSERT INTO sys_user_role(user_id,role_id) VALUES(:u,:r)")
                    .param("u", id).param("r", r).update());
        }
    }

    /**
     * 查询角色列表及其菜单权限 ID。
     */
    @GetMapping("/roles")
    @PreAuthorize("hasAuthority('system:role:list')")
    ApiResponse<?> roles() {
        var rows = jdbc.sql("SELECT * FROM sys_role ORDER BY id").query().listOfRows();
        rows.forEach(x -> x.put("menu_ids", jdbc.sql("SELECT menu_id FROM sys_role_menu WHERE role_id=:id")
                .param("id", x.get("id")).query(Long.class).list()));
        return ApiResponse.ok(rows);
    }

    /**
     * 新增角色并绑定菜单。
     */
    @PostMapping("/roles")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    @Transactional
    ApiResponse<?> addRole(@Valid @RequestBody RoleForm f) {
        long id = jdbc.sql("INSERT INTO sys_role(name,code,description,status) VALUES(:n,:c,:d,:s) RETURNING id")
                .param("n", f.name()).param("c", f.code()).param("d", f.description())
                .param("s", f.status() == null || f.status()).query(Long.class).single();
        setRoleMenus(id, f.menuIds());
        log.info("新增角色 id={} name={} code={} menus={}", id, f.name(), f.code(), f.menuIds());
        return ApiResponse.ok(Map.of("id", id));
    }

    /**
     * 编辑角色并重置菜单权限。
     */
    @PutMapping("/roles/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    @Transactional
    ApiResponse<?> editRole(@PathVariable long id, @Valid @RequestBody RoleForm f) {
        jdbc.sql("UPDATE sys_role SET name=:n,code=:c,description=:d,status=:s,updated_at=now() WHERE id=:id")
                .param("n", f.name()).param("c", f.code()).param("d", f.description())
                .param("s", f.status() == null || f.status()).param("id", id).update();
        setRoleMenus(id, f.menuIds());
        log.info("编辑角色 id={} name={} code={} status={} menus={}",
                id, f.name(), f.code(), f.status(), f.menuIds());
        return ApiResponse.ok();
    }

    /**
     * 删除角色（超级管理员角色不可删除）。
     */
    @DeleteMapping("/roles/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> delRole(@PathVariable long id) {
        if (id == 1) {
            throw new IllegalArgumentException("超级管理员角色不能删除");
        }
        jdbc.sql("DELETE FROM sys_role WHERE id=:id").param("id", id).update();
        log.info("删除角色 id={}", id);
        return ApiResponse.ok();
    }

    /**
     * 重置角色菜单关联。
     */
    private void setRoleMenus(long id, List<Long> ids) {
        jdbc.sql("DELETE FROM sys_role_menu WHERE role_id=:id").param("id", id).update();
        if (ids != null) {
            ids.forEach(m -> jdbc.sql("INSERT INTO sys_role_menu(role_id,menu_id) VALUES(:r,:m)")
                    .param("r", id).param("m", m).update());
        }
    }

    /**
     * 查询全部菜单。
     */
    @GetMapping("/menus")
    @PreAuthorize("hasAuthority('system:menu:list')")
    ApiResponse<?> menus() {
        return ApiResponse.ok(jdbc.sql("SELECT * FROM sys_menu ORDER BY sort_order,id").query().listOfRows());
    }

    /**
     * 新增菜单，type 默认 MENU、sortOrder 默认 0、visible 默认 true。
     */
    @PostMapping("/menus")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> addMenu(@Valid @RequestBody MenuForm f) {
        long id = jdbc.sql("INSERT INTO sys_menu(parent_id,name,path,icon,permission,type,sort_order,visible) "
                        + "VALUES(:p,:n,:pa,:i,:pe,:t,:s,:v) RETURNING id")
                .param("p", f.parentId()).param("n", f.name()).param("pa", f.path()).param("i", f.icon())
                .param("pe", f.permission()).param("t", f.type() == null ? "MENU" : f.type())
                .param("s", f.sortOrder() == null ? 0 : f.sortOrder())
                .param("v", f.visible() == null || f.visible()).query(Long.class).single();
        log.info("新增菜单 id={} name={} path={} permission={}", id, f.name(), f.path(), f.permission());
        return ApiResponse.ok(Map.of("id", id));
    }

    /**
     * 编辑菜单。
     */
    @PutMapping("/menus/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> editMenu(@PathVariable long id, @Valid @RequestBody MenuForm f) {
        jdbc.sql("UPDATE sys_menu SET parent_id=:p,name=:n,path=:pa,icon=:i,permission=:pe,type=:t,"
                        + "sort_order=:s,visible=:v,updated_at=now() WHERE id=:id")
                .param("p", f.parentId()).param("n", f.name()).param("pa", f.path()).param("i", f.icon())
                .param("pe", f.permission()).param("t", f.type()).param("s", f.sortOrder())
                .param("v", f.visible()).param("id", id).update();
        log.info("编辑菜单 id={} name={} path={} permission={}", id, f.name(), f.path(), f.permission());
        return ApiResponse.ok();
    }

    /**
     * 删除菜单及其所有子孙菜单（递归 CTE）。
     */
    @DeleteMapping("/menus/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> delMenu(@PathVariable long id) {
        jdbc.sql("WITH RECURSIVE menu_tree AS (SELECT id FROM sys_menu WHERE id=:id "
                        + "UNION ALL SELECT m.id FROM sys_menu m JOIN menu_tree t ON m.parent_id=t.id) "
                        + "DELETE FROM sys_menu WHERE id IN (SELECT id FROM menu_tree)")
                .param("id", id).update();
        log.info("删除菜单及子孙菜单 id={}", id);
        return ApiResponse.ok();
    }

    /**
     * 查询全部部门。
     */
    @GetMapping("/departments")
    ApiResponse<?> depts() {
        return ApiResponse.ok(jdbc.sql("SELECT * FROM sys_department ORDER BY sort_order,id").query().listOfRows());
    }

    /**
     * 新增部门。
     */
    @PostMapping("/departments")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> addDept(@Valid @RequestBody DeptForm f) {
        long id = jdbc.sql("INSERT INTO sys_department(parent_id,name,leader,phone,sort_order,status) "
                        + "VALUES(:p,:n,:l,:ph,:s,:st) RETURNING id")
                .param("p", f.parentId()).param("n", f.name()).param("l", f.leader()).param("ph", f.phone())
                .param("s", f.sortOrder() == null ? 0 : f.sortOrder())
                .param("st", f.status() == null || f.status()).query(Long.class).single();
        log.info("新增部门 id={} name={} parentId={}", id, f.name(), f.parentId());
        return ApiResponse.ok(Map.of("id", id));
    }

    /**
     * 编辑部门。
     */
    @PutMapping("/departments/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> editDept(@PathVariable long id, @Valid @RequestBody DeptForm f) {
        jdbc.sql("UPDATE sys_department SET parent_id=:p,name=:n,leader=:l,phone=:ph,sort_order=:s,"
                        + "status=:st,updated_at=now() WHERE id=:id")
                .param("p", f.parentId()).param("n", f.name()).param("l", f.leader()).param("ph", f.phone())
                .param("s", f.sortOrder()).param("st", f.status()).param("id", id).update();
        log.info("编辑部门 id={} name={} parentId={}", id, f.name(), f.parentId());
        return ApiResponse.ok();
    }

    /**
     * 删除部门。
     */
    @DeleteMapping("/departments/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    ApiResponse<?> delDept(@PathVariable long id) {
        jdbc.sql("DELETE FROM sys_department WHERE id=:id").param("id", id).update();
        log.info("删除部门 id={}", id);
        return ApiResponse.ok();
    }

}
