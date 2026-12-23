package demo.ticket.user;

/** app_user 資料列。 */
public record AppUser(long id, String username, String passwordHash, String role) {
}
