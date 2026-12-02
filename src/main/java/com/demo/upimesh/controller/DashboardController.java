package com.demo.upimesh.controller;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.ui.Model;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

@Controller
public class DashboardController {

    private final Environment environment;

    public DashboardController(Environment environment) {
        this.environment = environment;
    }

    @GetMapping("/")
    public String home(Model model) {
        model.addAttribute("resetEnabled",
                !environment.acceptsProfiles(Profiles.of("deployment")));
        return "dashboard";
    }
}
