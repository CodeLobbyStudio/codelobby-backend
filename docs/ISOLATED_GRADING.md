# Bezpieczne testy Java

Run i Submit wymagają konfiguracji metody w javaPublicTests/javaHiddenTests:

```json
{
  "mainClass": "PublicTests",
  "testIds": ["public-1"],
  "method": {
    "className": "Solution",
    "methodName": "countVowels",
    "parameterTypes": ["String"],
    "returnType": "int"
  }
}
```

Testy tworzą argumenty i oczekiwane wyniki za pomocą biblioteki Runnera:

```java
import codelobby.testing.Cases;

public class PublicTests {
    public static void main(String[] args) throws Exception {
        try (var tests = new Cases()) {
            tests.equal("public-1", 3, "codelobby");
        }
    }
}
```

Testy nie wywołują już Solution i nie zapisują własnych werdyktów JSON.
Runner uruchamia generator w oddzielnej piaskownicy. Do piaskownicy uczestnika
przekazuje argumenty, a porównanie wyniku wykonuje po swojej stronie.

Obsługiwane są publiczne metody static oraz int, long, boolean, double, String
i jednowymiarowe tablice tych typów. Dane konfiguracji należą do autora i są
przypinane do lobby wraz z testami. Uczestnik nadal przesyła tylko pliki EDITABLE.

Stare zadania można odczytać, lecz ich Run/Submit jest blokowany kodem
ISOLATED_TESTS_REQUIRED. Należy poprawić testy i utworzyć nowe zadanie/lobby.
Nie należy modyfikować snapshotów trwającej lub archiwalnej sesji.

Migracja V18 zachowuje poprzednie oceny w legacy_grade/legacy_public_evaluation,
ale przestaje przedstawiać je jako zweryfikowane. Dawne zlecenia nie są ponawiane.
Nowe odpowiedzi Runnera wymagają gradingIntegrity=EXTERNAL_COMPARISON; brak
oznaczenia albo stary HOST_TESTS_IN_PARTICIPANT_SANDBOX powoduje odrzucenie.

Zaktualizowano wbudowane zadanie „Suma elementów”, przykład countVowels, smoke
Submit oraz zadanie z 48 przypadkami. Formularz frontendu wymaga analogicznej
konfiguracji metody i szablonu Cases; aktualizacja jest w paczce przekazania frontendu.
