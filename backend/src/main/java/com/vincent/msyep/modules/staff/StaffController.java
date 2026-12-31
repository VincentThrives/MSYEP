package com.vincent.msyep.modules.staff;

import com.vincent.msyep.common.ApiResponse;
import com.vincent.msyep.common.exception.ResourceNotFoundException;
import com.vincent.msyep.modules.user.Role;
import com.vincent.msyep.modules.user.User;
import com.vincent.msyep.modules.user.UserRepository;
import com.vincent.msyep.modules.user.UserService;
import com.vincent.msyep.modules.user.dto.CreateUserRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

@RestController
@RequestMapping("/api/v1/staff")
public class StaffController {

    private final StaffRepository repo;
    private final UserRepository users;
    private final UserService userService;

    public StaffController(StaffRepository repo, UserRepository users, UserService userService) {
        this.repo = repo;
        this.users = users;
        this.userService = userService;
    }

    @GetMapping
    public ApiResponse<List<Staff>> list(@RequestParam(required = false) String zoneId,
                                         @RequestParam(required = false) String centerId) {
        if (zoneId != null) return ApiResponse.ok(repo.findByZoneId(zoneId));
        if (centerId != null) return ApiResponse.ok(repo.findByCenterId(centerId));
        return ApiResponse.ok(repo.findAll());
    }

    /**
     * Create a staff member. When an Admin or Super Admin includes a password, a STAFF-role
     * login is created too, signing in with the staff member's email.
     */
    @PostMapping
    @PreAuthorize("hasAnyRole('SUPER_ADMIN','ADMIN','ZONE','CENTER')")
    public ApiResponse<Staff> create(@RequestBody Staff staff) {
        staff.setId(null);
        staff.setLoginUserId(null);
        tidy(staff);
        rejectDuplicate(staff, null);

        String password = takePassword(staff);
        if (password == null) {
            return ApiResponse.ok("Staff created", repo.save(staff));
        }
        User login = createLogin(staff, password);
        staff.setLoginUserId(login.getId());
        try {
            return ApiResponse.ok("Staff and login created", repo.save(staff));
        } catch (RuntimeException e) {
            users.deleteById(login.getId()); // don't leave a login without its staff record
            throw e;
        }
    }

    /**
     * Update a staff member and keep its login in step: name and email are copied to the
     * login, and a password (Admins only) resets it, or creates a login if there is none yet.
     */
    @PutMapping("/{id}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN','ADMIN','ZONE','CENTER')")
    public ApiResponse<Staff> update(@PathVariable String id, @RequestBody Staff staff) {
        Staff existing = repo.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Staff not found: " + id));
        staff.setId(id);
        tidy(staff);
        rejectDuplicate(staff, id);
        String password = takePassword(staff);

        // The link is the server's to keep; never take it from the request.
        User login = existing.getLoginUserId() == null ? null
                : users.findById(existing.getLoginUserId()).orElse(null);

        if (login == null) {
            staff.setLoginUserId(null);
            if (password != null) {
                staff.setLoginUserId(createLogin(staff, password).getId());
                return ApiResponse.ok("Staff updated and login created", repo.save(staff));
            }
            return ApiResponse.ok("Staff updated", repo.save(staff));
        }

        staff.setLoginUserId(login.getId());
        String newEmail = emailKey(staff.getEmail());
        if (newEmail == null) {
            throw new IllegalArgumentException("Email is required: it is this staff member's login.");
        }
        if (!newEmail.equals(login.getEmail())) {
            if (!isAdmin()) {
                throw new IllegalArgumentException(
                        "Only an Admin can change the email of a staff member who has a login.");
            }
            users.findByEmail(newEmail).filter(u -> !u.getId().equals(login.getId())).ifPresent(u -> {
                throw new IllegalArgumentException("Email already in use by another login: " + newEmail);
            });
            login.setEmail(newEmail);
        }
        login.setName(staff.getName());
        users.save(login);
        if (password != null) userService.resetPassword(login.getId(), password);
        return ApiResponse.ok(password != null ? "Staff updated and password reset" : "Staff updated",
                repo.save(staff));
    }

    /** Delete a staff member together with their login, so they can no longer sign in. */
    @DeleteMapping("/{id}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN','ADMIN','ZONE','CENTER')")
    public ApiResponse<Void> delete(@PathVariable String id) {
        Staff existing = repo.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Staff not found: " + id));
        if (existing.getLoginUserId() != null) {
            users.findById(existing.getLoginUserId())
                    .filter(u -> u.getRole() == Role.STAFF)
                    .ifPresent(u -> users.deleteById(u.getId()));
        }
        repo.deleteById(id);
        return ApiResponse.ok("Staff deleted", null);
    }

    // ---- Login helpers ----

    /** Pull the write-only password off the request; only Admins may set one. */
    private String takePassword(Staff s) {
        String password = s.getPassword();
        s.setPassword(null);
        if (!StringUtils.hasText(password)) return null;
        if (!isAdmin()) {
            throw new IllegalArgumentException("Only an Admin or Super Admin can set a staff login password.");
        }
        if (password.trim().length() < 6) {
            throw new IllegalArgumentException("Password must be at least 6 characters.");
        }
        return password;
    }

    private User createLogin(Staff s, String password) {
        String email = emailKey(s.getEmail());
        if (email == null) {
            throw new IllegalArgumentException("Email is required to create a login: it is the username.");
        }
        if (users.existsByEmail(email)) {
            throw new IllegalArgumentException("A login with email " + email + " already exists.");
        }
        return userService.create(new CreateUserRequest(
                s.getName(), email, password, Role.STAFF, null, null, null));
    }

    private static boolean isAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream()
                .map(a -> a.getAuthority())
                .anyMatch(a -> Objects.equals(a, "ROLE_SUPER_ADMIN") || Objects.equals(a, "ROLE_ADMIN"));
    }

    // ---- Duplicate protection ----

    /** Trim the identifying fields so stored values compare cleanly. */
    private static void tidy(Staff s) {
        if (s.getName() != null) s.setName(s.getName().trim().replaceAll("\\s+", " "));
        if (s.getPhone() != null) s.setPhone(s.getPhone().trim());
        if (s.getEmail() != null) s.setEmail(s.getEmail().trim());
    }

    /**
     * A staff member is the same person if another record has the same phone number
     * (compared on its last 10 digits, so "07026828329" = "+91 70268 28329"),
     * or the same email (case-insensitive). Names alone may repeat (two people can share one).
     */
    private void rejectDuplicate(Staff s, String selfId) {
        String phone = phoneKey(s.getPhone());
        String email = emailKey(s.getEmail());
        if (phone == null && email == null) return;
        for (Staff other : repo.findAll()) {
            if (selfId != null && selfId.equals(other.getId())) continue;
            if (phone != null && phone.equals(phoneKey(other.getPhone()))) {
                throw new IllegalArgumentException("A staff member with phone " + s.getPhone()
                        + " already exists (" + other.getName() + ").");
            }
            if (email != null && email.equals(emailKey(other.getEmail()))) {
                throw new IllegalArgumentException("A staff member with email " + s.getEmail()
                        + " already exists (" + other.getName() + ").");
            }
        }
    }

    static String phoneKey(String phone) {
        if (phone == null) return null;
        String digits = phone.replaceAll("\\D", "");
        if (digits.isEmpty()) return null;
        return digits.length() > 10 ? digits.substring(digits.length() - 10) : digits;
    }

    static String emailKey(String email) {
        if (email == null || email.isBlank()) return null;
        return email.trim().toLowerCase(Locale.ROOT);
    }
}
