package com.example.memberhub.golden;

import java.text.Normalizer;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Maps common nicknames to a formal first name. Deliberately small and explicit: a wrong entry causes a wrong merge. */
public final class Nicknames {
    private static final Map<String, String> TO_FORMAL = new HashMap<>();

    static {
        add("william", "bill", "billy", "will", "willie");
        add("robert", "bob", "bobby", "rob", "robbie");
        add("michael", "mike", "mikey", "mick");
        add("francisco", "paco", "pancho");
        add("dolores", "lola", "lolita");
        add("elizabeth", "liz", "beth", "betty");
        add("katherine", "kate", "katie", "kathy", "kat");
        add("margaret", "peggy", "maggie", "meg");
        add("jonathan", "jon", "jonny");
        add("raymond", "ray");
        add("stanley", "stan");
        add("harold", "harry", "hal");
        add("clifford", "cliff");
        add("alejandro", "alex");
        add("guadalupe", "lupe", "lupita");
        add("leon", "leo");
        add("rosa", "rosie");
    }

    private static void add(String formal, String... nicks) {
        for (String n : nicks) TO_FORMAL.put(n, formal);
    }

    private Nicknames() {}

    /** Lower case, accents stripped, letters only ("Mei-Ling" -> "meiling"). */
    public static String normalize(String name) {
        if (name == null) return "";
        String s = Normalizer.normalize(name, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
    }

    public static String canonical(String firstName) {
        String n = normalize(firstName);
        return TO_FORMAL.getOrDefault(n, n);
    }

    public static boolean isFormal(String firstName) {
        String n = normalize(firstName);
        return !TO_FORMAL.containsKey(n);
    }
}
