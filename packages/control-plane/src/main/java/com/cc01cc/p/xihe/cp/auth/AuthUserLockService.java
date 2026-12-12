package com.cc01cc.p.xihe.cp.auth;

import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.Optional;
import java.util.UUID;

@Service
public class AuthUserLockService {
    private final UserRepository userRepository;
    public AuthUserLockService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }
    @Transactional
    public Optional<User> lockAndFind(UUID userId) {
        return userRepository.findByIdForUpdate(userId);
    }
}
