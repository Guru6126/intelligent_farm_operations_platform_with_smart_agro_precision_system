package com.farmverse.farmverse_chatbot.agro;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.farmverse.farmverse_chatbot.agro.FarmerData.FarmCrop;
import com.farmverse.farmverse_chatbot.agro.FarmerData.FarmRecord;
import com.farmverse.farmverse_chatbot.agro.FarmerData.Farmer;
import com.farmverse.farmverse_chatbot.agro.FarmerData.Harvest;

/**
 * Answers questions about a named farm ("Show Ravi Demo Farm details") and
 * about farms in a place ("Show farms in Paritala", "How many farms in
 * Guntur?") in English, Telugu and Hindi.
 *
 * Every farm name, location and crop is read from the database on each
 * question. Nothing is hardcoded here except ordinary language words.
 */
final class FarmLookup {

    private FarmLookup() {
    }

    private static final Pattern WORD =
            Pattern.compile("[\\p{L}\\p{M}\\p{N}]+");

    private static final Pattern PLACE_SPLIT =
            Pattern.compile("[,;/|()]+");

    // Words that only mean "farm"; they are not part of a distinctive name.
    private static final Set<String> FARM_WORDS = Set.of(
            "farm", "farms", "పొలం", "పొలాలు", "పొలాల", "పొలము",
            "ఫారం", "ఫార్మ్", "खेत", "खेतों", "फार्म");

    private record Farm(
            Farmer owner,
            String name,
            String location,
            List<FarmCrop> rows) {
    }

    private record Place(String label, String key, List<String> tokens) {
    }

    static Optional<FarmerChat.Result> answer(
            FarmerRepository repo,
            String question,
            String lang,
            boolean roman) throws SQLException {

        if (FarmerQueryParser.isGeneralAdvice(question)) {
            return Optional.empty();
        }

        List<String> q = words(question);

        if (q.isEmpty()) {
            return Optional.empty();
        }

        List<Farm> farms = loadFarms(repo);

        if (farms.isEmpty()) {
            return Optional.empty();
        }

        boolean script = q.stream().anyMatch(Translit::isScript);
        boolean farmWord = FarmerQueryParser.mentionsFarm(question);
        String joined = " " + String.join(" ", q) + " ";

        // 1. A farm name stored in the database, e.g. "Ravi Demo Farm".
        List<Farm> named = matchByName(farms, q, joined, script, farmWord);

        if (!named.isEmpty()) {
            if (FarmerQueryParser.mentionsHarvest(question)) {
                return Optional.of(
                        harvests(repo, named, lang, roman));
            }

            return Optional.of(new FarmerChat.Result(
                    details(named, lang, roman), "RECORDS"));
        }

        // 2. A location stored in the database, e.g. "farms in Paritala".
        //    Needs a farm word and a request for records, so advice such as
        //    "best crop for farms in Guntur" is left to the normal answer.
        if (!farmWord
                || !(q.size() <= 4
                || FarmerQueryParser.asksForRecords(question))) {
            return Optional.empty();
        }

        List<Place> places = new ArrayList<>(places(farms).values());
        List<Place> asked = new ArrayList<>();

        for (Place p : places) {
            if (placeInQuestion(p, q, joined, script)) {
                asked.add(p);
            }
        }

        if (asked.isEmpty()) {
            return Optional.empty();
        }

        List<Farm> inPlace = farmsInPlaces(farms, asked);

        inPlace = cropFilter(inPlace, joined);

        if (inPlace == null) {
            return Optional.empty();
        }

        List<String> labels = new ArrayList<>();
        asked.forEach(p -> labels.add(p.label()));
        String place = String.join(", ", labels);

        if (inPlace.isEmpty()) {
            return Optional.of(new FarmerChat.Result(
                    FarmerReplies.farmCountInPlace(
                            place, 0, lang, roman),
                    "RECORDS"));
        }

        if (FarmerQueryParser.asksCount(question)) {
            return Optional.of(new FarmerChat.Result(
                    FarmerReplies.farmCountInPlace(
                            place, inPlace.size(), lang, roman),
                    "RECORDS"));
        }

        return Optional.of(new FarmerChat.Result(
                FarmerReplies.farmsInPlace(
                        place, inPlace.size(), lang, roman)
                        + "\n\n" + details(inPlace, lang, roman),
                "RECORDS"));
    }

    // ------------------------------------------------------------------
    // Loading
    // ------------------------------------------------------------------

    private static List<Farm> loadFarms(FarmerRepository repo)
            throws SQLException {

        Map<String, Farm> byKey = new LinkedHashMap<>();

        for (FarmRecord record : repo.allFarmRows()) {
            FarmCrop row = record.farm();

            String key = record.farmer().id()
                    + "|" + row.farmName() + "|" + row.location();

            byKey.computeIfAbsent(key, k -> new Farm(
                    record.farmer(),
                    row.farmName(),
                    row.location(),
                    new ArrayList<>())).rows().add(row);
        }

        return new ArrayList<>(byKey.values());
    }

    // ------------------------------------------------------------------
    // Farm name matching
    // ------------------------------------------------------------------

    private static List<Farm> matchByName(
            List<Farm> farms,
            List<String> q,
            String joined,
            boolean script,
            boolean farmWord) {

        int best = 0;
        List<Farm> out = new ArrayList<>();

        for (Farm f : farms) {
            List<String> n = words(f.name());

            if (n.isEmpty() || String.join("", n).length() < 3) {
                continue;
            }

            // A one-word farm name is only trusted next to a farm word.
            if (n.size() == 1 && !farmWord) {
                continue;
            }

            int score = 0;
            List<String> core = core(n);

            if (joined.contains(" " + String.join(" ", n) + " ")) {
                score = 100 + n.size();

            } else if (core.size() >= 2 && core.size() < n.size()
                    && joined.contains(
                            " " + String.join(" ", core) + " ")) {
                score = 50 + core.size();

            } else if (script) {
                score = scriptScore(core.isEmpty() ? n : core, q);
            }

            if (score == 0) {
                continue;
            }

            if (score > best) {
                best = score;
                out.clear();
                out.add(f);

            } else if (score == best) {
                out.add(f);
            }
        }

        return out;
    }

    private static List<String> core(List<String> name) {
        List<String> out = new ArrayList<>();

        for (String w : name) {
            if (!FARM_WORDS.contains(w)) {
                out.add(w);
            }
        }

        return out;
    }

    /** Telugu/Hindi spelling of an English farm name, by sound skeleton. */
    private static int scriptScore(List<String> nameTokens, List<String> q) {
        if (nameTokens.isEmpty()) {
            return 0;
        }

        for (String nt : nameTokens) {
            String sk = Translit.skeleton(nt);

            if (sk.length() < 2 || !hasSound(sk, q, false)) {
                return 0;
            }
        }

        boolean strong = nameTokens.size() >= 2
                || Translit.skeleton(nameTokens.get(0)).length() >= 3;

        return strong ? 40 + nameTokens.size() : 0;
    }

    private static boolean hasSound(
            String skeleton, List<String> q, boolean allowSuffix) {

        for (String token : q) {
            String s = Translit.skeleton(token);

            if (s.equals(skeleton)) {
                return true;
            }

            // Telugu/Hindi attach endings such as "లో" (in) to the place.
            if (allowSuffix
                    && Translit.isScript(token)
                    && skeleton.length() >= 3
                    && s.startsWith(skeleton)
                    && s.length() <= skeleton.length() + 2) {
                return true;
            }
        }

        return false;
    }

    // ------------------------------------------------------------------
    // Location matching
    // ------------------------------------------------------------------

    private static Map<String, Place> places(List<Farm> farms) {
        Map<String, Place> out = new LinkedHashMap<>();

        for (Farm f : farms) {
            for (Place p : placesOf(f.location())) {
                out.putIfAbsent(p.key(), p);
            }
        }

        return out;
    }

    private static List<Place> placesOf(String location) {
        List<Place> out = new ArrayList<>();

        if (location == null) {
            return out;
        }

        for (String piece : PLACE_SPLIT.split(location)) {
            List<String> t = words(piece);

            boolean hasLetters = t.stream().anyMatch(
                    w -> w.codePoints().anyMatch(Character::isLetter));

            if (hasLetters && String.join("", t).length() >= 3) {
                out.add(new Place(
                        piece.trim(), String.join(" ", t), t));
            }
        }

        return out;
    }

    private static boolean placeInQuestion(
            Place p, List<String> q, String joined, boolean script) {

        if (joined.contains(" " + p.key() + " ")) {
            return true;
        }

        if (!script) {
            return false;
        }

        for (String token : p.tokens()) {
            String sk = Translit.skeleton(token);

            if (sk.length() < 3 || !hasSound(sk, q, true)) {
                return false;
            }
        }

        return true;
    }

    private static List<Farm> farmsInPlaces(
            List<Farm> farms, List<Place> asked) {

        Set<String> wanted = new LinkedHashSet<>();
        asked.forEach(p -> wanted.add(p.key()));

        List<Farm> strict = new ArrayList<>();
        List<Farm> any = new ArrayList<>();

        for (Farm f : farms) {
            Set<String> have = new LinkedHashSet<>();
            placesOf(f.location()).forEach(p -> have.add(p.key()));

            if (have.containsAll(wanted)) {
                strict.add(f);
            }

            for (String w : wanted) {
                if (have.contains(w)) {
                    any.add(f);
                    break;
                }
            }
        }

        return strict.isEmpty() ? any : strict;
    }

    /**
     * "Farms growing rice in Paritala": keep only farms that grow a crop
     * named in the question. Returns null when a crop is named but nothing
     * matches, so the normal flow can answer instead.
     */
    private static List<Farm> cropFilter(List<Farm> farms, String joined) {
        Set<String> named = new LinkedHashSet<>();

        for (Farm f : farms) {
            for (FarmCrop row : f.rows()) {
                if (row.cropName() == null) {
                    continue;
                }

                String c = String.join(" ", words(row.cropName()));

                if (!c.isEmpty() && (joined.contains(" " + c + " ")
                        || joined.contains(" " + c + "s "))) {
                    named.add(c);
                }
            }
        }

        if (named.isEmpty()) {
            return farms;
        }

        List<Farm> out = new ArrayList<>();

        for (Farm f : farms) {
            for (FarmCrop row : f.rows()) {
                if (row.cropName() != null && named.contains(
                        String.join(" ", words(row.cropName())))) {
                    out.add(f);
                    break;
                }
            }
        }

        return out.isEmpty() ? null : out;
    }

    // ------------------------------------------------------------------
    // Replies
    // ------------------------------------------------------------------

    private static String details(
            List<Farm> farms, String lang, boolean roman) {

        List<String> parts = new ArrayList<>();

        for (Farm f : farms) {
            parts.add(FarmerReplies.farmsAndCrops(
                    f.owner().name(), f.rows(), lang, roman));
        }

        return String.join("\n\n", parts);
    }

    private static FarmerChat.Result harvests(
            FarmerRepository repo,
            List<Farm> farms,
            String lang,
            boolean roman) throws SQLException {

        List<String> parts = new ArrayList<>();
        boolean any = false;

        for (Farm f : farms) {
            List<Harvest> rows = new ArrayList<>();

            for (Harvest h : repo.harvests(
                    f.owner().id(), null, null, null)) {
                if (h.farmName() != null
                        && h.farmName().equalsIgnoreCase(f.name())) {
                    rows.add(h);
                }
            }

            any |= !rows.isEmpty();

            parts.add(FarmerReplies.harvests(
                    f.name(), rows, null, lang, roman));
        }

        return new FarmerChat.Result(
                String.join("\n\n", parts),
                any ? "RECORDS" : "NO_HARVESTS");
    }

    // ------------------------------------------------------------------

    private static List<String> words(String text) {
        List<String> out = new ArrayList<>();

        if (text == null) {
            return out;
        }

        Matcher m = WORD.matcher(text.toLowerCase(Locale.ROOT));

        while (m.find()) {
            out.add(m.group());
        }

        return out;
    }
}
