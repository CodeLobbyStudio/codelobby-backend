# Najkrótszy fragment tablicy — większa próba Javy

Zadanie wymaga znalezienia najkrótszego spójnego fragmentu o sumie co najmniej K,
również przy liczbach ujemnych. Limit danych to 200 000 elementów. Oczekiwany
algorytm używa sum prefiksowych i kolejki monotonicznej, O(n) czasu i pamięci.
Treść do formularza jest w `statement.txt`.

Projekt w `starter` zawiera jeden plik EDITABLE, dwa READ_ONLY, jeden VISIBLE_TEST
i jeden HIDDEN_TEST. Run wykonuje 8 testów, Submit łącznie 48 (8 jawnych i 40
niejawnych). Małe testy losowe używają stałego ziarna oraz niezależnej wyroczni
O(n²); duże przypadki mają oczekiwane wyniki wyznaczone z ich konstrukcji.
Największe dane są generowane w sandboxie, bez dużych plików wejściowych w API.

## Import w interfejsie

1. W formularzu tworzenia lobby wybierz **Zacznij od zera**, wpisz tytuł i treść,
   ustaw poziom **Trudne** i zaimportuj pięć plików Java z `starter`.
2. Sprawdź odtworzoną strukturę. Solution.java pozostaje do edycji;
   InputGuide.java i example/ExampleData.java ustaw jako tylko do odczytu.
   PublicTests.java to testy jawne, HiddenTests.java to testy niejawne.
3. Klasy uruchamiające: PublicTests i HiddenTests. Jawne identyfikatory to
   public-01 … public-08, niejawne hidden-01 … hidden-40 (pełne listy daje JSON
   wygenerowany poniższym skryptem).
4. Lobby dla czterech uczestników potrzebuje pięciu miejsc łącznie z prowadzącym.

## Powtarzalna próba czterech kont

Przy uruchomionym lokalnym backendzie, Runnerze Java i Judge0 1.2.0:

```powershell
py -3 scripts/stress_java_lobby.py --report <katalog-wynikow>/report.json --task-json <katalog-wynikow>/task.json
```

Opcjonalny `--session-file <lokalny-plik>` zapisuje dane demonstracyjnych kont
do późniejszego logowania w przeglądarce. Ten plik zawiera tokeny i hasła;
nie dodawaj go do repozytorium ani paczki ze źródłami.

Skrypt tworzy prowadzącego, czterech uczestników i osobne konto obserwatora do
sprawdzenia odmowy dostępu. Cztery wątki czekają na barierze przed Run i ponownie
przed Submit. Raport zawiera rozrzut czasów wysłania żądań, opóźnienia HTTP,
przejścia QUEUED/RUNNING/FINISHED, trwałe wyniki i benchmarki.

| Konto | Rozwiązanie | Oczekiwany wynik |
| --- | --- | --- |
| Anna | Kolejka w tablicy, O(n) | ACCEPTED, 48/48 |
| Bartek | ArrayDeque, O(n) | ACCEPTED, 48/48 |
| Celina | Zwykłe okno przesuwne | WRONG_ANSWER (nie działa dla liczb ujemnych) |
| Dawid | Przegląd wszystkich fragmentów, O(n²) | TIME_LIMIT_EXCEEDED |

Skrypt dodatkowo sprawdza uwierzytelnianie, katalog autora, limity lobby,
uprawnienia, blokadę edycji plików testowych przez API, wersję zadania, błędy
kompilacji, postęp uczestników, jednorazowe oddanie, archiwum kodu i zachowany
wynik publicznego Run. Zapisuje dane testowe w wybranym backendzie.

Czas żądania HTTP obejmuje kolejkę, kompilację i wykonanie. Benchmark Runnera
jest osobną metryką CPU, z rundami rozgrzewkowymi i pomiarowymi. Nie należy
porównywać tych dwóch czasów bezpośrednio. W lokalnym sprawdzeniu Judge0 zwracał
zero dla pamięci szczytowej; raport zachowuje wartość otrzymaną z silnika.
