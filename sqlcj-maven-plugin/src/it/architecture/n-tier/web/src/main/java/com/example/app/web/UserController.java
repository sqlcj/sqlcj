package com.example.app.web;

import com.example.app.service.UserService;

public class UserController {
    private final UserService userService;

    public UserController(UserService userService) {
        this.userService = userService;
    }

    public String showNames() {
        return String.join(", ", userService.listNames());
    }
}
