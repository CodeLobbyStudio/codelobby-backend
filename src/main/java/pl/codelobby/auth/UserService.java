package pl.codelobby.auth;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import pl.codelobby.auth.dto.UpdateProfileRequest;
import pl.codelobby.auth.dto.UserProfileResponse;
import pl.codelobby.common.error.ApiException;

import java.util.EnumSet;
import java.util.List;

@Service
public class UserService {

    private final UserRepository userRepository;
    private final UserIdentityRepository identities;

    public UserService(UserRepository userRepository, UserIdentityRepository identities) {
        this.userRepository = userRepository;
        this.identities = identities;
    }

    @Transactional(readOnly = true)
    public UserProfileResponse getProfile(Long userId) {
        return toProfile(requireUser(userId));
    }

    @Transactional
    public UserProfileResponse updateProfile(Long userId, UpdateProfileRequest request) {
        User user = requireUser(userId);
        user.updateProfile(request.firstName(), request.lastName());
        return toProfile(user);
    }

    private User requireUser(Long userId) {
        return userRepository.findById(userId)
                .filter(user -> !user.isDeleted())
                .orElseThrow(() -> new ApiException(
                        HttpStatus.UNAUTHORIZED,
                        "INVALID_TOKEN",
                        "Invalid access token"
                ));
    }

    UserProfileResponse toProfile(User user) {
        return new UserProfileResponse(
                user.getId(),
                user.getEmail(),
                user.getCreatedAt(),
                user.getFirstName(),
                user.getLastName(),
                user.getStudentNumber(),
                user.getAcademicEmail() == null ? null : new UserProfileResponse.Academic(
                        user.getAcademicEmail(),
                        user.getAcademicInstitution(),
                        user.isAcademicStudent(),
                        user.getAcademicVerifiedAt()),
                user.hasPassword(),
                signInMethods(user)
        );
    }

    /**
     * What the person can sign in with, in the order of SignInMethod. A code by e-mail always works
     * and is not listed; a provider used only before identities were stored appears at its next use.
     */
    private List<SignInMethod> signInMethods(User user) {
        var methods = EnumSet.noneOf(SignInMethod.class);
        if (user.hasPassword()) methods.add(SignInMethod.PASSWORD);
        methods.addAll(identities.findProviders(user.getId()));
        return List.copyOf(methods);
    }
}
