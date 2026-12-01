package com.mirukusora26.soj.web;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
class WorkspaceController {
    @GetMapping("/workspace")
    String workspace() {
        return "forward:/workspace.html";
    }
}
