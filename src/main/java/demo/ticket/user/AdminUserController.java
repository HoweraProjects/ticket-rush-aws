package demo.ticket.user;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 規格書第 6.1 節：批次建立購票者帳號，給壓測與展示用。 */
@RestController
@RequestMapping("/api/admin/users")
public class AdminUserController {

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;

    public AdminUserController(UserRepository users, PasswordEncoder passwordEncoder) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
    }

    @PostMapping("/bulk")
    BulkUsersResponse bulkCreate(@Valid @RequestBody BulkUsersRequest body) {
        // 同一個密碼只算一次雜湊，2,000 個帳號也只要一次 BCrypt
        String hash = passwordEncoder.encode(body.password());
        int created = users.insertBuyers(body.prefix(), body.count(), hash);
        return new BulkUsersResponse(body.count(), created, body.count() - created,
                username(body.prefix(), 1), username(body.prefix(), body.count()));
    }

    private static String username(String prefix, int n) {
        return prefix + String.format("%04d", n);
    }

    record BulkUsersRequest(
            @NotBlank @Pattern(regexp = "[a-z][a-z0-9_]{0,19}") String prefix,
            @Min(1) @Max(9999) int count,
            @NotBlank @Size(min = 8, max = 128) String password) {
    }

    record BulkUsersResponse(int requested, int created, int skipped, String firstUsername, String lastUsername) {
    }
}
