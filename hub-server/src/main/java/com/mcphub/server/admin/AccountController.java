package com.mcphub.server.admin;

import com.mcphub.server.store.AdminRole;
import com.mcphub.server.store.AdminRow;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 「管理员」接口：账号列表、审批、停用、启用、改角色。角色检查在 {@link AdminAuthFilter}。
 */
@RestController
@RequestMapping("/admin/api/admins")
public class AccountController {

    // 列表里显示 union_id 的后几位
    private static final int FEISHU_ID_CHARS = 8;

    /**
     * 列表项，不含密码摘要和完整的飞书 union_id。feishuId 是 union_id 的后 8 位，没有绑定飞书时为 null；
     * 飞书姓名和头像本人可以改，审批时靠它分辨是不是同一个人。
     */
    record AccountView(long id, String displayName, String feishuId, AdminRole role, String status,
                       boolean hasPassword, boolean feishuBound, String avatar, Instant appliedAt) {

        static AccountView of(AdminRow a) {
            return new AccountView(a.id(), a.displayName(), shortFeishuId(a.feishuUnionId()), a.role(),
                    a.status().name(), a.hasPassword(), a.feishuBound(), a.feishuAvatar(), a.appliedAt());
        }

        private static String shortFeishuId(String unionId) {
            if (unionId == null) {
                return null;
            }
            return unionId.length() <= FEISHU_ID_CHARS ? unionId : unionId.substring(unionId.length() - FEISHU_ID_CHARS);
        }
    }

    /** 改角色请求体。 */
    record RoleRequest(String role) {
    }

    private final AccountService service;

    public AccountController(AccountService service) {
        this.service = service;
    }

    @GetMapping
    List<AccountView> list() {
        return service.list().stream().map(AccountView::of).toList();
    }

    @PostMapping("/{id}/approve")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void approve(@PathVariable long id, @RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        service.approve(admin, id);
    }

    @PostMapping("/{id}/reject")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void reject(@PathVariable long id, @RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        service.reject(admin, id);
    }

    @PostMapping("/{id}/enable")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void enable(@PathVariable long id, @RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        service.enable(admin, id);
    }

    @PostMapping("/{id}/disable")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void disable(@PathVariable long id, @RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        service.disable(admin, id);
    }

    @PutMapping("/{id}/role")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void role(@PathVariable long id, @RequestBody RoleRequest req,
              @RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        AdminRole role;
        try {
            role = AdminRole.valueOf(req.role());
        } catch (IllegalArgumentException | NullPointerException e) {
            throw ApiException.badRequest("角色只能是 ADMIN 或 MEMBER");
        }
        service.changeRole(admin, id, role);
    }
}
