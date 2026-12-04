package pl.codelobby.auth;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AcademicDomainsTest {

    private final AcademicDomains domains = new AcademicDomains();

    @Test
    void readsTheUniversityAndStudentNumberFromAStudentAddress() {
        var academic = domains.of("200200@Student.PWR.edu.pl").orElseThrow();

        assertEquals("student.pwr.edu.pl", academic.domain());
        assertEquals("Politechnika Wrocławska", academic.institution());
        assertTrue(academic.student());
        assertEquals("200200", academic.studentNumber());
    }

    @Test
    void readsANumberWithTheLetterSAsAtPolitechnikaGdanska() {
        var academic = domains.of("s187654@student.pg.edu.pl").orElseThrow();

        assertEquals("Politechnika Gdańska", academic.institution());
        assertEquals("187654", academic.studentNumber());
    }

    @Test
    void aNamedAddressGivesTheUniversityWithoutANumber() {
        var student = domains.of("anna.kowalska@student.uj.edu.pl").orElseThrow();
        var staff = domains.of("jan.kowalski@pwr.edu.pl").orElseThrow();

        assertEquals("Uniwersytet Jagielloński", student.institution());
        assertTrue(student.student());
        assertNull(student.studentNumber());
        assertEquals("Politechnika Wrocławska", staff.institution());
        assertFalse(staff.student());
        assertNull(staff.studentNumber());
    }

    @Test
    void findsTheUniversityAboveAFacultyDomain() {
        assertEquals("Uniwersytet Warszawski", domains.of("a@stud.uw.edu.pl").orElseThrow().institution());
        assertEquals("Politechnika Śląska", domains.of("a@student.polsl.pl").orElseThrow().institution());
        // mimuw.edu.pl is not listed itself: an unnamed .edu.pl address, still a student's.
        var faculty = domains.of("ab123@students.mimuw.edu.pl").orElseThrow();
        assertNull(faculty.institution());
        assertTrue(faculty.student());
    }

    @Test
    void anyOtherEduPlDomainCountsWithoutAName() {
        var academic = domains.of("ola@wsiz.edu.pl").orElseThrow();

        assertNull(academic.institution());
        assertFalse(academic.student());
        assertNull(academic.studentNumber());
    }

    @Test
    void numbersAreOnlyWholeLocalPartsOfFiveToEightDigits() {
        assertNull(domains.of("1234@student.pwr.edu.pl").orElseThrow().studentNumber());
        assertNull(domains.of("123456789@student.pwr.edu.pl").orElseThrow().studentNumber());
        assertNull(domains.of("ab123456@student.pwr.edu.pl").orElseThrow().studentNumber());
        assertEquals("00123456", domains.of("00123456@pw.edu.pl").orElseThrow().studentNumber());
    }

    @Test
    void refusesOrdinaryAndMalformedAddresses() {
        for (String email : new String[]{
                "123456@gmail.com", "ada@edu.pl", "ada@pwr.edu.pl.evil.com", "ada@evilpwr.edu.pl.com",
                "ada@", "@pwr.edu.pl", "no-at", "ada@pwr..edu.pl", "ada@.pwr.edu.pl", null
        }) {
            assertTrue(domains.of(email).isEmpty(), String.valueOf(email));
        }
        // A look-alike ending is not the university: evilpwr.edu.pl is just some .edu.pl.
        assertNull(domains.of("ada@evilpwr.edu.pl").orElseThrow().institution());
    }
}
