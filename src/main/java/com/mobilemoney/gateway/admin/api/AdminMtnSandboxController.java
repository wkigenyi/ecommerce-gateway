package com.mobilemoney.gateway.admin.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.provider.mtn.MtnSandboxProvisioner;

/** Sandbox-only helper: {@code POST /api/admin/dev/mtn/sandbox-user} creates an MTN API user and key. */
@RestController
@RequestMapping("/api/admin/dev/mtn")
@ConditionalOnProperty(name = "gateway.providers.mtn.target-environment", havingValue = "sandbox",
        matchIfMissing = true)
class AdminMtnSandboxController {

    record CreateSandboxUserRequest(String subscriptionKey, String callbackHost) {}

    private final MtnSandboxProvisioner provisioner;

    AdminMtnSandboxController(MtnSandboxProvisioner provisioner) {
        this.provisioner = provisioner;
    }

    @PostMapping("/sandbox-user")
    @ResponseStatus(HttpStatus.CREATED)
    MtnSandboxProvisioner.SandboxUser create(@RequestBody(required = false) CreateSandboxUserRequest req) {
        return req == null ? provisioner.create(null, null) : provisioner.create(req.subscriptionKey(), req.callbackHost());
    }
}
