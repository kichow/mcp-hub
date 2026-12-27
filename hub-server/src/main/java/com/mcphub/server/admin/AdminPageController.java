package com.mcphub.server.admin;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 后台页面入口：/admin 与 /admin/ 都转发到前端打包出的 index.html，页面本身不需要登录。
 */
@Controller
public class AdminPageController {

    @GetMapping({"/admin", "/admin/"})
    public String index() {
        return "forward:/admin/index.html";
    }
}
