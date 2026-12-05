package pl.codelobby.auth;

import jakarta.persistence.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.Instant;

@Entity
@Table(name = "app_users")
public class User {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 320)
    private String email;

    @Column(name = "password_hash", nullable = false, length = 255)
    private String passwordHash;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "first_name", length = 80)
    private String firstName;

    @Column(name = "last_name", length = 80)
    private String lastName;

    @Column(name = "student_number", length = 32)
    private String studentNumber;

    /** A confirmed university address ("Potwierdź uczelnię"), its university and whether it is a student's. */
    @Column(name = "academic_email", length = 320, unique = true)
    private String academicEmail;

    @Column(name = "academic_institution", length = 160)
    private String academicInstitution;

    @Column(name = "academic_student")
    private Boolean academicStudent;

    @Column(name = "academic_verified_at")
    private Instant academicVerifiedAt;

    /** When the person proved the address is theirs (a link from it, Google, GitHub); null until then. */
    @Column(name = "email_verified_at")
    private Instant emailVerifiedAt;

    /** The person chose the password (not so for accounts made with Google or GitHub). */
    @Column(name = "password_set", nullable = false)
    private boolean passwordSet = true;

    /** The version of the terms (Regulamin) the person accepted, and when. */
    @Column(name = "terms_version", length = 32)
    private String termsVersion;

    @Column(name = "terms_accepted_at")
    private Instant termsAcceptedAt;

    /** When the account was deleted; its personal data is gone since. */
    @Column(name = "deleted_at")
    private Instant deletedAt;

    protected User() {
    }

    public User(String email, String passwordHash) {
        this.email = email;
        this.passwordHash = passwordHash;
    }

    public Long getId() {
        return id;
    }

    public String getEmail() {
        return email;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public String getFirstName() {
        return firstName;
    }

    public String getLastName() {
        return lastName;
    }

    /**
     * The student number read from the confirmed university address. One typed in by hand before
     * that (when the profile still had the field) stays in the column but is not shown.
     */
    public String getStudentNumber() {
        return academicEmail == null ? null : studentNumber;
    }

    public String getDisplayName() {
        return firstName == null || lastName == null ? null : firstName + " " + lastName;
    }

    /** The name a provider shares, for a new account; each part cut to the column's 80 characters. */
    void nameFromProvider(String firstName, String lastName) {
        if (firstName == null || firstName.isBlank() || lastName == null || lastName.isBlank()) return;
        this.firstName = firstName.strip().substring(0, Math.min(80, firstName.strip().length()));
        this.lastName = lastName.strip().substring(0, Math.min(80, lastName.strip().length()));
    }

    public String getAcademicEmail() {
        return academicEmail;
    }

    public String getAcademicInstitution() {
        return academicInstitution;
    }

    public boolean isAcademicStudent() {
        return Boolean.TRUE.equals(academicStudent);
    }

    public Instant getAcademicVerifiedAt() {
        return academicVerifiedAt;
    }

    public boolean isEmailVerified() {
        return emailVerifiedAt != null;
    }

    public Instant getEmailVerifiedAt() {
        return emailVerifiedAt;
    }

    void verifyEmail(Instant at) {
        if (emailVerifiedAt == null) emailVerifiedAt = at;
    }

    /** A password the person chose (registering, a new password). */
    void changePassword(String passwordHash) {
        this.passwordHash = passwordHash;
        this.passwordSet = true;
    }

    /** A password nobody knows: the account signs in only with a provider, or not at all. */
    void dropPassword(String unknownPasswordHash) {
        this.passwordHash = unknownPasswordHash;
        this.passwordSet = false;
    }

    public String getTermsVersion() {
        return termsVersion;
    }

    public Instant getTermsAcceptedAt() {
        return termsAcceptedAt;
    }

    void acceptTerms(String version, Instant at) {
        this.termsVersion = version;
        this.termsAcceptedAt = at;
    }

    public boolean hasPassword() {
        return passwordSet;
    }

    public boolean isDeleted() {
        return deletedAt != null;
    }

    void changeEmail(String email) {
        this.email = email;
    }

    /**
     * Deleting the account: every personal detail goes. The row stays (as "Usunięte konto") so
     * results in other people's lobbies keep adding up, without anything that names the person.
     */
    void anonymize(String unknownPasswordHash, Instant at) {
        this.email = "usuniete-" + id + "@usuniete.invalid";
        dropPassword(unknownPasswordHash);
        this.firstName = "Usunięte";
        this.lastName = "konto";
        this.studentNumber = null;
        this.academicEmail = null;
        this.academicInstitution = null;
        this.academicStudent = null;
        this.academicVerifiedAt = null;
        this.deletedAt = at;
    }

    void confirmAcademic(String email, String institution, boolean student, String studentNumber, Instant at) {
        this.academicEmail = email;
        this.academicInstitution = institution;
        this.academicStudent = student;
        this.studentNumber = studentNumber;
        this.academicVerifiedAt = at;
    }

    void updateProfile(String firstName, String lastName) {
        this.firstName = firstName;
        this.lastName = lastName;
    }
}
