
package pl.codelobby.lobby;

import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface LobbyMemberRepository
        extends JpaRepository<LobbyMember, Long> {

    Optional<LobbyMember> findByLobby_IdAndUser_Id(
            Long lobbyId,
            Long userId
    );

    boolean existsByLobby_IdAndUser_Id(
            Long lobbyId,
            Long userId
    );

    long countByLobby_Id(Long lobbyId);

    @EntityGraph(attributePaths = "user")
    List<LobbyMember> findAllByLobby_Id(Long lobbyId);

    @EntityGraph(attributePaths = "lobby")
    List<LobbyMember> findAllByUser_Id(Long userId);
}
