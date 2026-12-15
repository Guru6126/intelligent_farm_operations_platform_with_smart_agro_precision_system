package com.farmverse.farmverse_chatbot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.farmverse.farmverse_chatbot.agro.AgroSchema;
import com.farmverse.farmverse_chatbot.agro.FarmerChat;
import com.farmverse.farmverse_chatbot.agro.FarmerData.Counts;
import com.farmverse.farmverse_chatbot.agro.FarmerData.FarmCrop;
import com.farmverse.farmverse_chatbot.agro.FarmerData.Farmer;
import com.farmverse.farmverse_chatbot.agro.FarmerData.FarmerTotal;
import com.farmverse.farmverse_chatbot.agro.FarmerData.Harvest;
import com.farmverse.farmverse_chatbot.agro.FarmerData.Summary;
import com.farmverse.farmverse_chatbot.agro.FarmerRepository;

/**
 * Farm-name, location, count and all-farms questions in English, Telugu
 * and Hindi, answered from an in-memory stand-in for the database.
 */
class FarmerChatFarmQueriesTest {

    // owner id, farm name, location, crops
    private static final String[][] FARMS = {
            {"1", "Kumaran Green Acres", "Guntur, Andhra Pradesh", "Rice,Tomato"},
            {"1", "Kumaran Demo Farm", "Paritala", "Rice"},
            {"2", "Ravi Demo Farm", "Paritala", "Maize"},
            {"2", "Ravi River Farm", "Vijayawada, Andhra Pradesh", "Chilli"},
            {"3", "Rani Cotton Farm", "Narasaraopet", "Cotton"},
            {"4", "Rao Fields", "Nellore", ""},
            {"5", "Priya Orchard", "Tenali", "Mango"},
            {"3", "Green Valley Farm", "Guntur, Andhra Pradesh", "Rice"},
            {"4", "Sunrise Farm", "Anantapur", "Groundnut"},
            {"5", "Lakshmi Farm", "Tenali", "Banana"},
            {"1", "Godavari Farm", "Rajahmundry", "Rice"},
            {"2", "Krishna Farm", "Vijayawada, Andhra Pradesh", "Cotton"},
            {"3", "Hill View Farm", "Anantapur", "Groundnut"},
            {"4", "Delta Farm", "Rajahmundry", "Rice"},
            {"5", "Palm Farm", "Tenali", "Coconut"},
            {"1", "River Bend Farm", "Nellore", "Rice"}
    };

    private static final String[][] USERS = {
            {"1", "Kumaran"}, {"2", "Ravi Kumar"}, {"3", "Geetha Rani"},
            {"4", "Arjun Rao"}, {"5", "Priya Sharma"}
    };

    private static class FakeRepository extends FarmerRepository {

        FakeRepository() {
            super(null, null);
        }

        @Override
        public AgroSchema schema() {
            return new AgroSchema("`", null, null, null, null, "kg");
        }

        @Override
        public List<Farmer> allFarmers() {
            List<Farmer> out = new ArrayList<>();
            for (String[] u : USERS) {
                out.add(new Farmer(u[0], u[1]));
            }
            return out;
        }

        @Override
        public List<FarmCrop> farmsAndCrops(String id) {
            List<FarmCrop> out = new ArrayList<>();
            for (String[] f : FARMS) {
                if (!f[0].equals(id)) {
                    continue;
                }
                if (f[3].isEmpty()) {
                    out.add(new FarmCrop(f[1], f[2], "4", "Loamy",
                            null, null, null, null, null, null));
                } else {
                    for (String c : f[3].split(",")) {
                        out.add(new FarmCrop(f[1], f[2], "4", "Loamy",
                                c, null, "Kharif", "Growing", null, null));
                    }
                }
            }
            return out;
        }

        @Override
        public Counts counts() {
            return new Counts(FARMS.length, 14, 12, 5, true);
        }

        @Override
        public List<String> cropNames() {
            return List.of("Rice", "Tomato", "Maize", "Chilli", "Cotton",
                    "Mango", "Groundnut", "Banana", "Coconut");
        }

        @Override
        public List<Farmer> findByWords(List<String> words) {
            List<Farmer> out = new ArrayList<>();
            for (Farmer f : allFarmers()) {
                for (String w : words) {
                    if (f.name().toLowerCase().contains(w)) {
                        out.add(f);
                        break;
                    }
                }
            }
            return out;
        }

        @Override
        public Summary summary(String id) {
            int farms = 0;
            for (String[] f : FARMS) {
                if (f[0].equals(id)) {
                    farms++;
                }
            }
            return new Summary(farms, farms, 1, LocalDate.of(2026, 11, 20));
        }

        @Override
        public List<Harvest> harvests(
                String id, LocalDate from, LocalDate to, String crop) {
            List<Harvest> out = new ArrayList<>();
            for (String[] f : FARMS) {
                if (f[0].equals(id) && !f[3].isEmpty()) {
                    out.add(new Harvest(f[1], f[3].split(",")[0],
                            LocalDate.of(2026, 11, 20), "100", "kg", null));
                }
            }
            return out;
        }

        @Override
        public List<FarmerTotal> farmersWithHarvests(
                LocalDate from, LocalDate to, String crop) {
            return List.of(
                    new FarmerTotal("Kumaran", 2, new BigDecimal("2450.5")),
                    new FarmerTotal("Geetha Rani", 1, new BigDecimal("450")));
        }
    }

    private final FarmerChat chat =
            new FarmerChat(FakeRepository::new, Clock.systemDefaultZone());

    private String ask(String question, String lang) {
        Optional<FarmerChat.Result> r = chat.answer(question, lang, false);
        assertTrue(r.isPresent(), "expected a database answer for: " + question);
        return r.get().answer();
    }

    private void assertNotRecords(String question) {
        assertFalse(chat.answer(question, "en", false).isPresent(), question);
    }

    private static int farmLines(String answer) {
        int n = 0;
        for (String line : answer.split("\n")) {
            if (line.startsWith("Farm: ")) {
                n++;
            }
        }
        return n;
    }

    @Test
    void allFarmsReturnsEveryRegisteredFarm() {
        for (String q : new String[] {
                "List all farms in the database",
                "Show all farms",
                "Show details of every farm",
                "Show details of every farm."}) {
            String a = ask(q, "en");
            assertTrue(a.contains("Registered farms (16)"), q);
            assertEquals(16, farmLines(a), q);
            assertFalse(a.contains("not found"), q);
        }
    }

    @Test
    void farmNameIsSearchedEvenThoughFarmerNameDiffers() {
        String a = ask("Show Ravi Demo Farm details", "en");
        assertTrue(a.contains("Ravi Demo Farm"));
        assertTrue(a.contains("Paritala"));
        assertFalse(a.contains("Ravi River Farm"));
        assertFalse(a.contains("not found"));
    }

    @Test
    void locationReturnsOnlyFarmsInThatLocation() {
        String a = ask("Show farms in Paritala", "en");
        assertTrue(a.contains("Farms in Paritala (2)"));
        assertTrue(a.contains("Ravi Demo Farm"));
        assertTrue(a.contains("Kumaran Demo Farm"));
        assertEquals(2, farmLines(a));
    }

    @Test
    void countQuestionsReturnFarmCountNotHarvestTotal() {
        for (String q : new String[] {
                "How many farms are registered?",
                "How many farms are there in the database?"}) {
            String a = ask(q, "en");
            assertTrue(a.contains("16 farms are registered"), q);
            assertFalse(a.toLowerCase().contains("harvest"), q);
        }

        assertTrue(ask("How many farms in Paritala?", "en")
                .contains("2 farm(s) are registered in Paritala"));
    }

    @Test
    void teluguAndHindiQuestionsAreUnderstood() {
        assertTrue(ask("అన్ని పొలాల వివరాలు చూపించు.", "te").contains("(16)"));
        assertTrue(ask("सभी खेतों की जानकारी दिखाओ।", "hi").contains("(16)"));
        assertTrue(ask("ఎన్ని పొలాలు నమోదయ్యాయి?", "te").contains("16"));
        assertTrue(ask("कितने खेत पंजीकृत हैं?", "hi").contains("16"));

        String te = ask("పరిటాలలో ఉన్న పొలాలు చూపించు", "te");
        assertTrue(te.contains("Ravi Demo Farm") && te.contains("Kumaran Demo Farm"));

        String hi = ask("पारितला में खेत दिखाओ", "hi");
        assertTrue(hi.contains("Ravi Demo Farm") && hi.contains("Kumaran Demo Farm"));

        assertTrue(ask("రవి డెమో ఫార్మ్ వివరాలు చూపించు", "te")
                .contains("Ravi Demo Farm"));
    }

    @Test
    void farmIsNeverTreatedAsAFarmerName() {
        String a = ask("Show details of every farm", "en");
        assertFalse(a.contains("Registered name checked"));
    }

    @Test
    void otherCountAndRankingQuestionsStillWork() {
        assertTrue(ask("How many farmers are registered?", "en")
                .contains("5 farmers are registered"));
        assertTrue(ask("How many crops are growing?", "en")
                .contains("crops are currently growing"));
        assertTrue(ask("Highest harvest farmer", "en")
                .contains("Highest harvest: Kumaran"));
        assertTrue(ask("Number of harvest records", "en")
                .contains("5 harvest records"));
    }

    @Test
    void existingFarmerQuestionsKeepWorking() {
        assertTrue(ask("Show Ravi Kumar's farm details", "en")
                .contains("Ravi River Farm"));
        assertTrue(ask("Kumaran last month harvest", "en")
                .contains("Kumaran - harvests"));
        assertTrue(ask("Show all farmers registered in the system", "en")
                .contains("Registered farmers (5)"));
    }

    @Test
    void adviceQuestionsGoToTheNormalAnswerFlow() {
        assertNotRecords("How can I grow rice?");
        assertNotRecords("When should I harvest wheat?");
        assertNotRecords("How to start a farm in Paritala?");
        assertNotRecords("best fertilizer for rice farms in Guntur");
        assertNotRecords("How many farms were there in United States in 1935");
    }
}
