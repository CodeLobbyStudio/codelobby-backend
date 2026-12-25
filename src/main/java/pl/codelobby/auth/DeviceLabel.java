package pl.codelobby.auth;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The short name of a device made from the browser's User-Agent header: the browser's family and the
 * system, "Chrome, Windows". It is all that is kept of the header; versions, models and the like
 * would single a person out and say nothing more to them.
 */
final class DeviceLabel {

    /** A name, and what gives it away in the header; the first match counts. */
    private record Sign(String name, List<String> marks) {
        Sign(String name, String... marks) {
            this(name, List.of(marks));
        }
    }

    /**
     * Nearly every browser also calls itself Chrome and Safari, so the ones that add their own name
     * come first. An empty name: a browser of another family, which is better left out than misnamed.
     */
    private static final List<Sign> BROWSERS = List.of(
            new Sign("Edge", "Edg/", "EdgA/", "EdgiOS/", "Edge/"),
            new Sign("Opera", "OPR/", "OPiOS/", "OPT/", "Opera"),
            new Sign("Firefox", "Firefox/", "FxiOS/"),
            new Sign("", "SamsungBrowser/", "YaBrowser/", "Vivaldi/", "DuckDuckGo/", "UCBrowser/"),
            new Sign("Chrome", "Chrome/", "CriOS/", "Chromium/"),
            new Sign("Safari", "Safari/"));

    /** iPhones and iPads also say "Mac OS X", Android also says "Linux". */
    private static final List<Sign> SYSTEMS = List.of(
            new Sign("iPhone", "iPhone"),
            new Sign("iPad", "iPad"),
            new Sign("Android", "Android"),
            new Sign("Windows", "Windows"),
            new Sign("macOS", "Macintosh", "Mac OS X"),
            new Sign("Linux", "Linux"));

    private DeviceLabel() {
    }

    /** Only the part that is known, when only one is; null when neither is. */
    static String of(String userAgent) {
        if (userAgent == null) return null;
        String label = Stream.of(BROWSERS, SYSTEMS)
                .map(signs -> name(signs, userAgent))
                .filter(name -> !name.isEmpty())
                .collect(Collectors.joining(", "));
        return label.isEmpty() ? null : label;
    }

    private static String name(List<Sign> signs, String userAgent) {
        return signs.stream()
                .filter(sign -> sign.marks().stream().anyMatch(userAgent::contains))
                .map(Sign::name)
                .findFirst()
                .orElse("");
    }
}
