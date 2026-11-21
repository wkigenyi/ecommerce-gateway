package com.mobilemoney.gateway.admin.api;

import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.admin.api.AdminDtos.CreateUserRequest;
import com.mobilemoney.gateway.admin.api.AdminDtos.UpdateUserRequest;
import com.mobilemoney.gateway.admin.api.AdminDtos.UserResponse;
import com.mobilemoney.gateway.user.UserService;

@RestController
@RequestMapping("/api/admin/users")
class AdminUserController {

    private final UserService users;

    AdminUserController(UserService users) {
        this.users = users;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    UserResponse create(@Valid @RequestBody CreateUserRequest req) {
        return UserResponse.of(users.create(req.username(), req.password(), req.role(), req.merchantId()));
    }

    @GetMapping
    List<UserResponse> list() {
        return users.list().stream().map(UserResponse::of).toList();
    }

    @PatchMapping("/{id}")
    UserResponse update(@PathVariable UUID id, @Valid @RequestBody UpdateUserRequest req) {
        return UserResponse.of(users.setEnabled(id, req.enabled()));
    }
}
