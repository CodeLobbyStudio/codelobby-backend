# CodeLobby Backend

[![Backend CI](https://github.com/CodeLobbyStudio/codelobby-backend/actions/workflows/ci.yml/badge.svg)](https://github.com/CodeLobbyStudio/codelobby-backend/actions/workflows/ci.yml)
## Uruchomienie lokalne

### Wymagania
- Java 21
- Docker Desktop do uruchomienia lokalnej bazy i testów integracyjnych

### Uruchomienie aplikacji

Najpierw uruchom bazę i ustaw `DB_PASSWORD` oraz `JWT_SECRET_BASE64`, jak opisano poniżej. Potem w katalogu backendu uruchom:

```powershell
.\mvnw.cmd spring-boot:run
```

### Uruchomienie testów

    .\mvnw.cmd clean verify

### Health check

http://localhost:8080/actuator/health

Oczekiwana odpowiedź:
{"status":"UP"}


## PostgreSQL i Flyway

Backend korzysta z PostgreSQL 17 i Flyway do zarządzania schematem bazy danych.

### Lokalna baza danych

Baza jest uruchamiana przez Docker Compose z repozytorium `codelobby-infra`.

W PowerShell:

```powershell
cd C:\dev\CodeLobby\codelobby-infra
docker compose --env-file .env -f local/compose.yaml up -d
```

Parametry lokalnego połączenia:
- Host: `127.0.0.1`
- Port: `55433`
- Database: `codelobby`
- Username: `codelobby`
- Password: z lokalnego pliku `codelobby-infra/.env`

### Uruchomienie backendu

W PowerShell, w katalogu `codelobby-backend`:

Poniższy fragment odczytuje hasło bazy z pliku `.env` i generuje lokalny sekret JWT. Obie zmienne będą ustawione w bieżącym oknie PowerShell.

```powershell
$line = Get-Content ..\codelobby-infra\.env |
    Where-Object { $_ -match '^POSTGRES_PASSWORD=' } |
    Select-Object -First 1

$env:DB_PASSWORD = $line.Substring('POSTGRES_PASSWORD='.Length)

$key = New-Object byte[] 32
$rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
$rng.GetBytes($key)
$rng.Dispose()
$env:JWT_SECRET_BASE64 = [Convert]::ToBase64String($key)

.\mvnw.cmd spring-boot:run
```

Sekret JWT musi mieć dokładnie 32 bajty po odkodowaniu Base64. Przy zmianie sekretu wcześniejsze tokeny przestają działać, więc przy kolejnych uruchomieniach możesz używać tej samej wartości. Nie zapisuj jej w repo.

Jeśli uruchamiasz aplikację z IntelliJ, dodaj `DB_PASSWORD` i `JWT_SECRET_BASE64` w konfiguracji uruchomienia: **Run → Edit Configurations → Environment variables**.

### Logowanie przez Google, Microsoft i GitHub

Wdrożenie na serwer (domena, HTTPS, klucze dostawców, poczta): [docs/WDROZENIE.md](docs/WDROZENIE.md).

Logowanie przez dostawcę działa jak w dużych aplikacjach: przekierowanie w tej samej karcie, kod autoryzacyjny z PKCE wymieniany na serwerze z sekretem klienta, a potem jednorazowy kod, który strona `/login/{dostawca}` wymienia na token CodeLobby. Dostawca bez ustawionych kluczy jest wyłączony (`SIGN_IN_PROVIDER_DISABLED`).

| Zmienna | Do czego |
| --- | --- |
| `GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET` | Klient OAuth typu „Aplikacja internetowa” w Google Cloud (Google Auth Platform → Klienci). |
| `GITHUB_CLIENT_ID`, `GITHUB_CLIENT_SECRET` | OAuth App na GitHubie (Settings → Developer settings → OAuth Apps). |
| `MICROSOFT_CLIENT_ID`, `MICROSOFT_CLIENT_SECRET` | Aplikacja w Microsoft Entra dla kont organizacji i osobistych; opcjonalne oświadczenia `email` i `xms_edov` w tokenie ID (szczegóły w docs/WDROZENIE.md). |
| `SIGN_IN_ALLOWED_ORIGINS` | Adresy frontu, na które wolno wrócić po logowaniu, rozdzielone przecinkami. Domyślnie `http://localhost:5187,http://127.0.0.1:5187`. |

Adres powrotu, który trzeba wpisać u dostawcy, to `<adres frontu>/api/auth/<google|microsoft|github>/callback` (dev serwer Vite przekazuje `/api` do backendu). Na froncie dostawców włącza `VITE_SIGN_IN_PROVIDERS=google,microsoft,github`.

Konto u dostawcy jest rozpoznawane po jego stałym identyfikatorze osoby (tabela `user_identities`), a nie po adresie. Adres e-mail liczy się tylko za pierwszym razem: potwierdzony przez dostawcę adres łączy logowanie z istniejącym kontem albo zakłada nowe. Potem adres może się zmienić u dostawcy i w CodeLobby, a logowanie dalej prowadzi do tego samego konta. Jeśli konto z tym adresem jest już połączone z innym kontem tego samego dostawcy (adres dostał ktoś inny), logowanie jest odrzucane i strona `/login` dostaje `error=other-account`. Konta sprzed migracji V38 dostają swój wpis przy najbliższym logowaniu przez dostawcę. `GET /api/users/me` zwraca `signInMethods`: listę z `PASSWORD`, `GOOGLE`, `GITHUB`, `MICROSOFT` (może być pusta; kod z maila działa zawsze).

### Potwierdzanie adresu e-mail i reset hasła

Konto założone przez e-mail i hasło działa dopiero po kliknięciu linku wysłanego na ten adres (`/verify-email?token=…`, ważny 24 godziny). Logowanie przed potwierdzeniem zwraca `EMAIL_NOT_VERIFIED`, a strona proponuje wysłanie linku ponownie. „Nie pamiętasz hasła?” wysyła link `/reset-password?token=…` (ważny godzinę), który też potwierdza adres.

- Linki są jednorazowe, w bazie jest tylko skrót SHA-256 (`email_tokens`). Kody, linki do nowego hasła i linki do zmiany adresu mają osobne limity: najwyżej jeden mail na minutę, a dziennie 20 kodów (z jednej sieci 8 na dany adres) i po 10 linków. Dzięki temu ktoś obcy, prosząc o kody na cudzy adres, nie odbierze właścicielowi drogi do konta.
- Ponowna rejestracja na niepotwierdzony adres wysyła nowy link z nowym hasłem. O haśle decyduje link, który ktoś kliknie, czyli właściciel skrzynki.
- Logowanie przez Google lub GitHuba na konto z niepotwierdzonym adresem potwierdza je i unieważnia dotychczasowe hasło (mógł je ustawić ktoś obcy).
- Adresów, których nie ma żadna skrzynka (`.test`, `.example`, `.invalid`, `.localhost`, `example.com`), nie da się zarejestrować (`EMAIL_NOT_DELIVERABLE`).
- Link prowadzi na adres strony, z której wysłano żądanie (nagłówek `Origin`), jeśli jest na liście `SIGN_IN_ALLOWED_ORIGINS`; inaczej na pierwszy adres z tej listy.

Wysyłka idzie przez SMTP, więc dostawcę zmienia się samą konfiguracją:

| Zmienna | Do czego |
| --- | --- |
| `MAIL_HOST`, `MAIL_PORT` | Serwer SMTP, np. `smtp.resend.com` / `587`, `smtp-relay.brevo.com` / `587`, `smtp.gmail.com` / `587`. |
| `MAIL_USERNAME`, `MAIL_PASSWORD` | Login i hasło SMTP (Resend: `resend` i klucz API; Gmail: adres i hasło aplikacji). |
| `MAIL_FROM` | Nadawca, np. `CodeLobby <no-reply@codelobby.dev>`. Domena musi być zweryfikowana u dostawcy (SPF i DKIM). |
| `MAIL_SECURITY` | `starttls` (domyślnie, port 587), `ssl` (port 465) albo `none`. |
| `MAIL_REQUIRED` | `true` na serwerze: bez `MAIL_HOST` aplikacja nie wystartuje. |

Bez `MAIL_HOST` (lokalnie) linki trafiają do logu backendu na poziomie WARN.

Na serwerze (domena `codelobby.dev`): `MAIL_FROM=CodeLobby <no-reply@codelobby.dev>`, `SIGN_IN_ALLOWED_ORIGINS=https://codelobby.dev` i adresy powrotu `https://codelobby.dev/api/auth/google/callback` oraz `https://codelobby.dev/api/auth/github/callback` u Google i GitHuba. Domena `.dev` działa wyłącznie przez HTTPS (przeglądarki wymuszają to dla całej końcówki).

### Samoobsługa konta (RODO)

Osoba zarządza kontem sama, w profilu:

- `POST /api/users/me/email`: nowy adres; link idzie na nowy adres, konto zmienia się po jego kliknięciu (`/verify-email`), a stary adres dostaje powiadomienie. Przy koncie z hasłem trzeba podać hasło.
- `POST /api/auth/password/change`: nowe hasło po podaniu obecnego; inne urządzenia są wylogowane, to dostaje nową sesję. Konto z Google lub GitHuba (`hasPassword: false`) ustawia pierwsze hasło linkiem z maila.
- `GET /api/auth/sessions`: urządzenia, na których osoba jest zalogowana (to, z którego pyta, jest pierwsze); `DELETE /api/auth/sessions/{id}` wylogowuje jedno z pozostałych. Z nagłówka przeglądarki zostaje w bazie tylko krótka nazwa („Chrome, Windows”), bez wersji i bez adresu IP.
- `GET /api/users/me/export`: plik JSON z kontem, połączonymi kontami dostawców, sesjami, lobby, rozwiązaniami, szkicami oraz tytułami i opisami zadań, także usuniętych (bez ocen, miejsc w rankingu i plików zadań).
- `POST /api/users/me/delete`: usunięcie konta po wpisaniu adresu (i hasła, jeśli jest). Dane osobowe znikają od razu (adres, imię i nazwisko, uczelnia, indeks, hasło, połączone konta dostawców, sesje, linki, szkice); rozwiązania i wyniki w lobby zostają jako „Usunięte konto”, żeby wyniki grupy się zgadzały. Adres jest potem wolny.

Błędne hasło to `403 PASSWORD_INCORRECT` (nie 401: sesja trwa dalej).

### Akceptacja Regulaminu

Pod przyciskami rejestracji i logowania stoi zdanie „Kontynuując (Zakładając konto), akceptujesz Regulamin i Politykę prywatności”, jak w GitHubie, Notion czy Linear. Nowe konto (formularz wysyła `acceptTerms`, start przez Google/GitHub `terms=true`) dostaje zapisaną wersję (`terms_version`, z `TERMS_VERSION`) i datę (`terms_accepted_at`); obie są w eksporcie danych. O zmianie Regulaminu uprzedza się w Serwisie i e-mailem co najmniej 14 dni wcześniej (Regulamin, punkt 14; wysyłki takiej wiadomości jeszcze nie ma w kodzie); kto się nie zgadza, usuwa konto.

### Konta testowe

Konta do wypróbowania CodeLobby (prowadzący i uczestnicy) tworzy się poleceniem, obok działającego serwera, z tą samą konfiguracją bazy:

```powershell
java -jar target/codelobby-backend-0.0.1-SNAPSHOT.jar --spring.main.web-application-type=none --app.test-accounts.create=10
```

Polecenie wypisuje `prowadzacy@lobby.test` i `uczestnik01@lobby.test`…`uczestnik10@lobby.test` z nowymi hasłami i kończy działanie. Konta są od razu potwierdzone. Domeny `lobby.test` nie ma żadna skrzynka, więc nikt nie założy w niej konta sam. Ponowne uruchomienie nadaje istniejącym kontom nowe hasła. Po testach:

```powershell
java -jar target/codelobby-backend-0.0.1-SNAPSHOT.jar --spring.main.web-application-type=none --app.test-accounts.disable=true
```

To ustawia wszystkim kontom testowym hasła, których nikt nie zna. Ich lobby i wyniki zostają w bazie.

### Uczelnia i numer indeksu

Uczelni i numeru indeksu nie da się wpisać ręcznie. Biorą się z potwierdzonego adresu uczelni: linkiem z maila po rejestracji albo przez Google lub GitHuba przy logowaniu (u GitHuba liczą się też dodatkowe zweryfikowane adresy konta, nie tylko główny). Przykład: `200200@student.pwr.edu.pl` daje Politechnikę Wrocławską i numer `200200`.

- Lista uczelni i ich domen jest w `src/main/resources/academic-domains.tsv` (instalacje USOS API i duże uczelnie spoza USOS). Każda inna domena `.edu.pl` też się liczy, bez nazwy uczelni.
- Numer indeksu jest odczytywany tylko wtedy, gdy cała część adresu przed `@` to 5–8 cyfr (albo `s` i cyfry, jak na Politechnice Gdańskiej). Adres typu `imie.nazwisko@student.uj.edu.pl` daje samą uczelnię.
- Jeden adres uczelni może należeć tylko do jednego konta.
- Konto założone przez e-mail i hasło dostaje uczelnię, kiedy jego adres uczelni zostanie potwierdzony linkiem z maila.
- Numer wpisany ręcznie dawniej, gdy profil miał jeszcze takie pole, zostaje w bazie, ale nie jest nigdzie pokazywany.

Flyway automatycznie wykonuje brakujące migracje podczas uruchamiania aplikacji.

Hibernate jest skonfigurowany z `ddl-auto=validate`, dlatego nie tworzy i nie aktualizuje tabel.

### Testy integracyjne

Wymagany jest uruchomiony Docker Desktop.

```powershell
.\mvnw.cmd clean verify
```

Testcontainers uruchamia osobny PostgreSQL na czas testów.

Testy nie korzystają z lokalnej bazy developerskiej. Mają też własny sekret JWT w `src/test/resources/application-test.yaml`, więc do testów nie trzeba ustawiać `DB_PASSWORD` ani `JWT_SECRET_BASE64`.

### Migracje

Pliki migracji znajdują się w:

`src/main/resources/db/migration`

Po wykonaniu migracji Flyway zapisuje jej historię w tabeli `flyway_schema_history`.

Nie należy modyfikować już zastosowanych i współdzielonych migracji. Kolejne zmiany schematu dodajemy jako nowe pliki `V2__...sql`, `V3__...sql` itd.
