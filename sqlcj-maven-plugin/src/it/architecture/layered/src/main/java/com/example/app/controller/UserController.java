package com.example.app.controller;

import com.example.app.service.UserService;

public class UserController {
    private final UserService userService;

    public UserController(UserService userService) {
        this.userService = userService;
    }

    public String showName(String email) {
        return userService.getByEmail(email).name();
    }
}
