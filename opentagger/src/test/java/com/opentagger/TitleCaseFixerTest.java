package com.opentagger;

import static org.junit.Assert.assertEquals;

import java.util.Set;
import org.junit.Test;

/** La capitalisation automatique ne corrige qu'un champ mal casé et n'abîme jamais une casse voulue (2026-12-05). */
public class TitleCaseFixerTest {

    private static final Set<String> LOWER = Set.of("de", "le", "la", "les", "du", "des", "et", "ou", "à", "au", "aux",
            "the", "of", "and", "or", "in", "on", "at", "to", "vs");
    private static final Set<String> PREFIXES = Set.of("Mc", "O'");

    private static String fix(String s) {
        return TitleCaseFixer.fix(s, LOWER, Set.of(), PREFIXES);
    }

    @Test
    public void mixedCaseFromADatabaseIsLeftAlone() {
        // Vrais titres de pending_identified abîmés par l'ancienne version.
        assertEquals("Seek Bromance (Avicii Vocal Edit)", fix("Seek Bromance (Avicii Vocal Edit)"));
        assertEquals("Feedback (GHP Orgapella)", fix("Feedback (GHP Orgapella)"));
        assertEquals("Dans les yeux d’Émilie", fix("Dans les yeux d’Émilie"));
        assertEquals("Magic Carillon (Also Playable Mono remix)", fix("Magic Carillon (Also Playable Mono remix)"));
        assertEquals("Mrs. Robinson [From \"The Graduate\"]", fix("Mrs. Robinson [From \"The Graduate\"]"));
        assertEquals("S.U.S. (Shut Up Slut)", fix("S.U.S. (Shut Up Slut)"));
        assertEquals("DJ Snake", fix("DJ Snake"));
        assertEquals("Armand van Helden", fix("Armand van Helden"));
    }

    @Test
    public void aSingleAllCapsNameIsAName() {
        assertEquals("ABBA", fix("ABBA"));
        assertEquals("AC/DC", fix("AC/DC"));
        assertEquals("INXS", fix("INXS"));
    }

    @Test
    public void shoutingAndWhisperingAreStillFixed() {
        assertEquals("Enter Sandman", fix("ENTER SANDMAN"));
        assertEquals("Sweet Dreams (Are Made of This)", fix("SWEET DREAMS (ARE MADE OF THIS)"));
        assertEquals("Sweet Dreams (Are Made of This)", fix("sweet dreams (are made of this)"));
        assertEquals("Live in the Ring", fix("live in the ring"));
        assertEquals("Paul McCartney", fix("PAUL MCCARTNEY"));
        assertEquals("Les Yeux de la Mama [Radio Edit]", fix("les yeux de la mama [radio edit]"));
    }

    @Test
    public void theLetterNotTheBracketTakesTheCapital() {
        assertEquals("Heavy on My Mind (Radio Mix)", fix("HEAVY ON MY MIND (RADIO MIX)"));
        assertEquals("Distress (\"Sending Out An Sos\")", fix("distress (\"sending out an sos\")"));
        assertEquals("¡Viva la Fiesta!", fix("¡viva la fiesta!"));
    }

    @Test
    public void shoutingAndWhisperingThresholds() {
        assertEquals(true, TitleCaseFixer.shouting("ENTER SANDMAN"));
        assertEquals(false, TitleCaseFixer.shouting("ABBA"));
        assertEquals(false, TitleCaseFixer.shouting("Enter SANDMAN"));
        assertEquals(true, TitleCaseFixer.whispering("eurythmics"));
        assertEquals(false, TitleCaseFixer.whispering("abc"));
        assertEquals(false, TitleCaseFixer.whispering("will.i.Am"));
    }
}
