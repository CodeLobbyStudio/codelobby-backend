# Wdrożenie na codelobby.dev

**Serwer stawiają skrypty:** instrukcja krok po kroku jest w repozytorium infrastruktury, `codelobby-infra/deployment/README.md` (zakup, przygotowanie, uruchomienie jednym poleceniem, kopie, cofanie). Ten dokument opisuje to, czego skrypty nie zrobią: domenę, konta u dostawców logowania i pocztę, oraz ustawienia serwera aplikacji.

## 1. Domena i HTTPS

- Końcówka `.dev` jest na liście HSTS przeglądarek: strona działa **wyłącznie przez HTTPS**, od pierwszego dnia. Certyfikat najprościej z Let's Encrypt (Caddy robi to sam).
- Rekordy DNS: `A` (i `AAAA`, jeśli jest IPv6) dla `codelobby.dev` na adres serwera.

## 2. Jeden adres dla frontu i backendu

Logowanie przez dostawców wraca na `https://codelobby.dev/api/auth/<dostawca>/callback`, a ciasteczko sesji jest dla `/api/auth`. Front i backend muszą więc być pod jedną domeną: serwer WWW serwuje zbudowany front i przekazuje `/api` do backendu (tak jak lokalnie robi to Vite).

Gotowa konfiguracja: `codelobby-infra/deployment/serwer/Caddyfile` i `compose.yaml`. Z internetu widać tylko Caddy (80 i 443); serwer aplikacji, runner, silnik i baza są w sieciach wewnętrznych.

## 3. Zmienne backendu na serwerze

| Zmienna | Wartość na serwerze |
| --- | --- |
| `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD` | Baza PostgreSQL produkcji. |
| `JWT_SECRET_BASE64` | Nowy, losowy klucz 32 bajty (nie ten z lokalnego). |
| `JWT_ACCESS_TOKEN_MINUTES` | Opcjonalnie; domyślnie 15. |
| `SIGN_IN_ALLOWED_ORIGINS` | `https://codelobby.dev` |
| `FORWARD_HEADERS_STRATEGY` | `native`: backend za Caddy widzi prawdziwy adres odwiedzającego (limity prób logowania liczą się na osobę, nie na cały serwer) i to, że strona jest na HTTPS (ciasteczko sesji dostaje `Secure`). |
| `GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET` | Klient OAuth „Aplikacja internetowa” (punkt 5). |
| `MICROSOFT_CLIENT_ID`, `MICROSOFT_CLIENT_SECRET` | Aplikacja w Microsoft Entra (punkt 6). |
| `GITHUB_CLIENT_ID`, `GITHUB_CLIENT_SECRET` | OAuth App na GitHubie (punkt 7). |
| `MAIL_HOST`, `MAIL_PORT`, `MAIL_USERNAME`, `MAIL_PASSWORD`, `MAIL_FROM`, `MAIL_SECURITY` | Resend: `smtp.resend.com`, `587`, `resend`, klucz API, `CodeLobby <no-reply@codelobby.dev>`, `starttls` (punkt 8). |
| `TERMS_VERSION` | Wersja Regulaminu, np. `2026-12-17` (taka jak „Obowiązuje od” na stronie). Zapisywana przy każdym nowym koncie. Po zmianie Regulaminu ogłoś ją w Serwisie i e-mailem co najmniej 14 dni wcześniej (jak mówi Regulamin) i ustaw nową wersję. |
| `MAIL_REQUIRED` | `true`: bez serwera poczty aplikacja nie wystartuje (bez maili nikt nie potwierdziłby konta). |
| `RUNNER_BASE_URL`, `CODELOBBY_INTERNAL_KEY`, `CODELOBBY_SPEED_RANKING_RUNNER_URL`, `CODELOBBY_SPEED_RANKING_RUNNER_KEY` | Runner, jak dotąd. |

Dostawca bez kluczy jest wyłączony; jego przycisku nie ma na stronie, jeśli nie ma go też w `VITE_SIGN_IN_PROVIDERS`.

## 4. Front

Buduje go `zbuduj.sh` z ustawieniami z `serwer.conf`: `LOGOWANIE` (przyciski dostawców, np. `google,github`) i `HOSTING` (firma w Polityce prywatności). Microsoft dopisz tam dopiero po zrobieniu punktu 6.

## 5. Google

W [Google Cloud Console](https://console.cloud.google.com/), projekt `codelobby-518006`, Google Auth Platform:

1. **Klienci**: w kliencie „CodeLobby web” dodaj
   - autoryzowane źródło JavaScript: `https://codelobby.dev`,
   - autoryzowany URI przekierowania: `https://codelobby.dev/api/auth/google/callback`.
2. **Branding**: nazwa „CodeLobby”, logo, adres strony głównej, **polityka prywatności** i **warunki korzystania** (Google wymaga tych stron do publikacji), autoryzowana domena `codelobby.dev`. Domenę trzeba potwierdzić w [Google Search Console](https://search.google.com/search-console) (rekord TXT w DNS).
3. **Odbiorcy**: **Opublikuj aplikację**. Teraz jest w trybie testowym i zalogować się mogą tylko dodani testerzy. Przy zakresach `openid email profile` Google nie wymaga weryfikacji aplikacji.

## 6. Microsoft

W [Microsoft Entra admin center](https://entra.microsoft.com/) (konto Microsoft z katalogiem; samo konto osobiste bez katalogu nie zarejestruje aplikacji):

1. **Rejestracje aplikacji → Nowa rejestracja**: nazwa „CodeLobby”, typ kont: **„Konta w dowolnym katalogu organizacyjnym i osobiste konta Microsoft”**, platforma **Web**, URI przekierowania `https://codelobby.dev/api/auth/microsoft/callback` (do testów lokalnych dodatkowo `http://localhost:5187/api/auth/microsoft/callback`).
2. **Certyfikaty i wpisy tajne → Nowy klucz tajny klienta**: wartość do `MICROSOFT_CLIENT_SECRET`, identyfikator aplikacji (klienta) do `MICROSOFT_CLIENT_ID`. Klucz wygasa (najdłużej po 24 miesiącach): zapisz datę i wymień go wcześniej.
3. **Konfiguracja tokenu → Dodaj opcjonalne oświadczenie**, typ tokenu **ID**: `email` i `xms_edov`. Bez `xms_edov` konta uczelniane i firmowe nie zalogują się (backend przyjmuje adres organizacji tylko wtedy, gdy Microsoft potwierdza, że organizacja jest właścicielem domeny; to ochrona przed przejęciem konta „nOAuth”). Konta osobiste (outlook.com, hotmail.com) działają bez tego.
4. **Uwierzytelnianie**: odpowiedź `ID tokens` nie jest potrzebna (logowanie używa kodu z PKCE).
5. **Weryfikacja wydawcy (publisher verification)**: wiele uczelni, także PWr, pozwala studentom zgadzać się tylko na aplikacje zweryfikowanych wydawców. Bez weryfikacji student zobaczy „Wymagana zgoda administratora”. Weryfikacja wymaga konta w Microsoft Cloud Partner Program (dla firmy lub działalności); inaczej trzeba poprosić administratora uczelni o zgodę dla aplikacji CodeLobby. Logowanie e-mailem i przez Google działa niezależnie od tego.

## 7. GitHub

Najlepiej osobna OAuth App dla produkcji (Settings → Developer settings → OAuth Apps → New): strona `https://codelobby.dev`, callback `https://codelobby.dev/api/auth/github/callback`. Client ID i nowy secret do `GITHUB_CLIENT_ID` i `GITHUB_CLIENT_SECRET`. Lokalna aplikacja „CodeLobby” zostaje do testów na `127.0.0.1:5187`.

## 8. Poczta: Resend

1. Załóż konto na [resend.com](https://resend.com), **Domains → Add domain**: `codelobby.dev`.
2. Wpisz w DNS rekordy, które poda Resend (SPF i DKIM; zalecany też DMARC, np. `v=DMARC1; p=none;`). Po weryfikacji maile nie trafiają do spamu.
3. **API Keys → Create** (uprawnienie „Sending access” dla `codelobby.dev`): klucz do `MAIL_PASSWORD`.
4. Zmienne: `MAIL_HOST=smtp.resend.com`, `MAIL_PORT=587`, `MAIL_USERNAME=resend`, `MAIL_FROM=CodeLobby <no-reply@codelobby.dev>`, `MAIL_REQUIRED=true`.

Do czasu domeny można wysyłać przez Gmail (`smtp.gmail.com`, hasło aplikacji konta codelobby.app@gmail.com).

## 9. Po uruchomieniu

`sprawdz.sh` sprawdza stronę z zewnątrz, a `proba-zajec.mjs` gra całe zajęcia z kontami testowymi (oba w `codelobby-infra/deployment`).

Sprawdź ręcznie: rejestracja e-mailem (mail dochodzi, link loguje), „Nie pamiętasz hasła?”, logowanie przez Google, Microsoft (konto osobiste i uczelniane) i GitHub, odświeżenie strony po kwadransie (sesja trwa), „Wyloguj ze wszystkich urządzeń” w profilu.

## Jak działa sesja

- Po zalogowaniu strona dostaje krótki token dostępu (15 minut, tylko w pamięci karty) i ciasteczko sesji `codelobby_session`: `HttpOnly` (skrypty go nie odczytają), `SameSite=Strict`, `Secure` na HTTPS, tylko dla `/api/auth`.
- Przed końcem tokenu i przy otwarciu strony ciasteczko kupuje nowy token (`POST /api/auth/refresh`). Sesja trwa 30 dni od ostatniego użycia, najdłużej 90 dni.
- Wylogowanie kończy sesję na serwerze; „Wyloguj ze wszystkich urządzeń” i nowe hasło kończą wszystkie sesje osoby. Inne karty tej przeglądarki wylogowują się i logują razem.
- W profilu widać urządzenia z trwającą sesją (`GET /api/auth/sessions`) i można wylogować wybrane (`DELETE /api/auth/sessions/{id}`). Token dostępu, który to urządzenie już ma, działa jeszcze najwyżej 15 minut. Sesje sprzed migracji V37 nie mają nazwy urządzenia.
- Raz dziennie (3:30) backend usuwa sesje i linki z maili, które skończyły się ponad tydzień wcześniej.
