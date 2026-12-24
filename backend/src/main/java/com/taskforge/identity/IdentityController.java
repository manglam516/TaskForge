package com.taskforge.identity;

import java.security.Principal;

import com.taskforge.api.Page;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
class IdentityController {
    private final IdentityService identity;

    IdentityController(IdentityService identity) {
        this.identity = identity;
    }

    @PostMapping("/auth/register")
    @ResponseStatus(HttpStatus.CREATED)
    Account.View register(@Valid @RequestBody IdentityService.Credentials credentials) {
        return identity.register(credentials);
    }

    @PostMapping("/auth/login")
    IdentityService.Token login(@Valid @RequestBody IdentityService.Credentials credentials) {
        return identity.login(credentials);
    }

    @GetMapping("/auth/me")
    Account.View me(Principal principal) {
        return identity.current(Long.parseLong(principal.getName()));
    }

    @GetMapping("/admin/users")
    Page<Account.View> users(@RequestParam(required = false) String status,
                             @RequestParam(defaultValue = "0") int offset,
                             @RequestParam(defaultValue = "20") int limit) {
        return identity.list(status, offset, limit);
    }

    record Status(String status) {}

    @PatchMapping("/admin/users/{id}/status")
    Account.View status(@PathVariable long id, @RequestBody Status request) {
        return identity.changeStatus(id, request.status());
    }
}
