package com.taskforge.identity;

import java.util.Optional;

import org.springframework.data.repository.Repository;

interface Accounts extends Repository<Account, Long> {
    Optional<Account> findByEmail(String email);
    Optional<Account> findById(long id);
}
