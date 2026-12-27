package com.mcphub.server.admin;

import com.mcphub.server.admin.DatasourceService.DatasourceDetail;
import com.mcphub.server.admin.DatasourceService.DatasourceRequest;
import com.mcphub.server.admin.DatasourceService.DatasourceView;
import com.mcphub.server.admin.DatasourceService.TestRequest;
import com.mcphub.server.admin.DatasourceService.TestResult;
import com.mcphub.server.store.AdminRow;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 数据源管理接口。不提供删除，数据源只能停用。查看对成员开放，其余接口只有管理员能调用（由 {@link RoleGuard} 在过滤器里拦）。
 */
@RestController
@RequestMapping("/admin/api/datasources")
public class DatasourceController {

    private final DatasourceService service;

    public DatasourceController(DatasourceService service) {
        this.service = service;
    }

    @GetMapping
    List<DatasourceView> list(@RequestParam(required = false) String type, @RequestParam(required = false) String env,
                              @RequestParam(required = false) String q) {
        return service.list(type, env, q);
    }

    @GetMapping("/{id}")
    DatasourceDetail get(@PathVariable long id) {
        return service.detail(id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    DatasourceView create(@RequestBody DatasourceRequest req,
                          @RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        return service.create(req, admin);
    }

    @PutMapping("/{id}")
    DatasourceView update(@PathVariable long id, @RequestBody DatasourceRequest req,
                          @RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        return service.update(id, req, admin);
    }

    @PostMapping("/{id}/enable")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void enable(@PathVariable long id, @RequestParam String version,
                @RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        service.setEnabled(id, true, parseVersion(version), admin);
    }

    @PostMapping("/{id}/disable")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void disable(@PathVariable long id, @RequestParam String version,
                 @RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        service.setEnabled(id, false, parseVersion(version), admin);
    }

    private static long parseVersion(String version) {
        try {
            long parsed = Long.parseLong(version);
            if (parsed > 0) {
                return parsed;
            }
        } catch (NumberFormatException ignored) {
            // 空值、非整数、重复参数或超出范围。
        }
        throw ApiException.badRequest("version 必须是正整数");
    }

    @PostMapping("/test")
    TestResult test(@RequestBody TestRequest req) {
        return service.test(req);
    }

    /**
     * 库名候选：用只读连接列出数据源上的库，排除系统库。只有管理员能调用（由过滤器拦）。
     *
     * @param id 数据源 ID
     * @return 库名，按名称排序
     */
    @GetMapping("/{id}/schemas")
    List<String> schemas(@PathVariable long id) {
        return service.schemas(id);
    }
}
