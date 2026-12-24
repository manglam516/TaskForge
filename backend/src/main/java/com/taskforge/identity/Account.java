package com.taskforge.identity;

import java.time.Instant;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "users")
class Account {
    @Id
    long id;
    String email;
    String passwordHash;
    String role;
    String status;
    Instant createdAt;
    Instant updatedAt;

    record View(String id, String email, String role, String status, Instant createdAt) {}

    View view() {
        return new View(Long.toString(id), email, role, status, createdAt);
    }

    boolean active() {
        return "ACTIVE".equals(status);
    }
}
