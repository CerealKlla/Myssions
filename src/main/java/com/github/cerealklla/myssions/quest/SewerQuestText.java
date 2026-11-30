package com.github.cerealklla.myssions.quest;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;

/**
 * Sewer quest wording -- explicit user spec, 2026-11-30: "Any NPC should be able to come up with a
 * quest relevant to them/their profession/their history", "use templates, but if the LLM is present
 * you could supercede the templates with the LLM generated quests instead right?"
 *
 * <ul>
 * <li><b>Templates</b>: a title per quest type and a description per (profession, quest type), picked
 *     from the issuing plot's zone type. Shown on the board offer and, once accepted, stored on the
 *     quest itself ({@link QuestText#packSewerText}) so the Quest Log/HUD show the same words.</li>
 * <li><b>LLM</b>: when Nuclyus' LLM is configured, a rewrite of the title/description is requested
 *     off-thread after acceptance and swapped in when it arrives. It only ever changes words -- what
 *     to kill/find, where, and how many always come from the quest itself -- and anything malformed
 *     (too long, multi-line, mentions numbers) is thrown away, leaving the template.</li>
 * </ul>
 * Descriptions never use {@code {location}} -- the Quest Log doesn't substitute it in descriptions --
 * so the town name is baked in at acceptance instead.
 */
public final class SewerQuestText {

    public record Text(String title, String description) {
    }

    private static final Map<Identifier, String> TITLES = Map.of(
            SewerQuests.CULL, "Trouble Below",
            SewerQuests.CLEAR_FLOOR, "Clear the Depths",
            SewerQuests.RETRIEVE, "Lost in the Dark",
            SewerQuests.FIND, "Gone Below",
            SewerQuests.RESCUE, "Lost Below");

    /** profession key -> {cull, clear, retrieve, find, rescue}; {town} is replaced with the town name. */
    private static final Map<String, List<String>> BY_PROFESSION = Map.ofEntries(
            Map.entry("farm", List.of(
                    "Something from the sewers under {town} has been getting into my fields at night and chewing the roots. Go down there and thin them out.",
                    "There's a way down below the sewers of {town}, and whatever lives there keeps coming up through my drainage ditch. Clear one of those floors for good.",
                    "My seed pouch went down the field drain and washed all the way below the sewers of {town}. That's next season's planting. Bring it back.",
                    "Grubb the Ratcatcher went down after whatever's eating my seed stores under {town} and never came back up. Find him.",
                    "Pip, the little one who helps me feed the chickens, chased a cat into the sewers under {town}. Please bring the child home.")),
            Map.entry("lumberyard", List.of(
                    "Things are crawling up out of the sewers under {town} and spooking my mules. Thin them out before someone gets hurt.",
                    "Whatever is down below the sewers of {town} keeps gnawing the support beams I sold the town. Clear one of those floors.",
                    "My good axe-head slipped down a grate in {town} and ended up somewhere deep below the sewers. It was my father's. Find it.",
                    "Grubb the Ratcatcher borrowed my lantern to go hunting under {town} and hasn't come back. Go find him.",
                    "Pip was playing on the log pile, fell through a grate, and wandered deep under {town}. Bring the child back up.")),
            Map.entry("town_hall", List.of(
                    "The council is fielding complaints: creatures from the sewers under {town} are coming up into the streets. Deal with them.",
                    "There's an old passage beneath the sewers of {town} that the town would rather not think about. Clear one of its floors.",
                    "A courier's satchel of town records went down a drain in {town} and ended up far below the sewers. We need it back.",
                    "The town sent Grubb the Ratcatcher into the sewers under {town} three days ago. He hasn't reported back. Find him.",
                    "One of the town's children, Pip, has gone missing in the sewers under {town}. Bring the child home and the town will remember it.")),
            Map.entry("traveling_merchant_stall", List.of(
                    "I don't sleep well here -- something keeps scratching up from the sewers under {town}. Thin them out and I'll make it worth your while.",
                    "A merchant hears things. There's a deeper level under the sewers of {town}, and it's crawling. Clear a floor and I'll pay.",
                    "A satchel of my best samples went down a drain in {town}. It's somewhere below the sewers now. Fetch it.",
                    "Grubb owes me money and went down into the sewers under {town} to dodge me. Find him -- I'd like a word.",
                    "Little Pip was minding my stall and chased a cat into the sewers under {town}. Please, find the child.")),
            Map.entry("grocer", List.of(
                    "Rats are one thing. Whatever's coming up out of the sewers under {town} into my cellar is another. Thin them out.",
                    "My cellar backs onto a passage below the sewers of {town}. Clear one of those floors so I can sleep again.",
                    "My ledger fell down the cellar drain and washed deep below the sewers of {town}. Every debt in town is in there. Get it back.",
                    "Grubb the Ratcatcher was clearing my cellar and followed something down below the sewers of {town}. He hasn't come back.",
                    "Pip, who sweeps my shop, chased a cat down the cellar drain into the sewers under {town}. Bring the child home.")),
            Map.entry("blacksmith", List.of(
                    "I've had to fight off two things that crawled up the forge drain from the sewers under {town}. Go down and thin them out.",
                    "There's a deeper level below the sewers of {town}. Clear a floor down there and I'll know my steel is worth something.",
                    "A satchel of my finest tongs and files went down the quench drain and ended up far below the sewers of {town}. Find it.",
                    "Grubb the Ratcatcher took one of my blades into the sewers under {town} and hasn't come back with it -- or himself.",
                    "Pip was pumping my bellows and wandered off down the forge drain into the sewers under {town}. Bring the child back.")),
            Map.entry("armorer", List.of(
                    "Whatever's down in the sewers under {town} has been testing my door at night. Go thin them out.",
                    "I'd like to know my armour holds up. Go clear a floor below the sewers of {town} and tell me how it fared.",
                    "A satchel of rivets and buckles slipped down a grate in {town} and is somewhere far below the sewers. I need them back.",
                    "Grubb the Ratcatcher went into the sewers under {town} in my second-best mail and hasn't come back. Find him.",
                    "Pip was polishing helmets for me and followed a cat into the sewers under {town}. Please bring the child home.")),
            Map.entry("restaurant", List.of(
                    "Something keeps climbing out of the drain behind my kitchen from the sewers under {town}. Thin them out before the inspector visits.",
                    "Below the sewers of {town} there's a deeper level, and the smell comes from there. Clear one of the floors.",
                    "My recipe book went down the kitchen drain and ended up far below the sewers of {town}. Bring it back, please.",
                    "Grubb the Ratcatcher went after the thing in my pantry and followed it below the sewers of {town}. He hasn't come back.",
                    "Pip, my little dishwasher, chased a cat down the kitchen drain into the sewers under {town}. Find the child.")),
            Map.entry("building_supplier", List.of(
                    "I keep hearing things in the sewers under {town} -- the ones I helped build. Go down and thin out whatever's in there.",
                    "There's a passage below the sewers of {town} that isn't on any plan I drew. Clear one of its floors.",
                    "A satchel of surveying tools fell through a grate in {town} and ended up far below the sewers. I need it back.",
                    "Grubb the Ratcatcher was checking my new drains under {town} and hasn't come back up. Go find him.",
                    "Pip was playing in my yard, slipped through an open drain, and wandered deep under {town}. Bring the child home.")),
            Map.entry("stonemason", List.of(
                    "Something has been scratching at the stonework of the sewers under {town} from the inside. Thin them out.",
                    "Below the sewers of {town} there's older stone than mine, and it's crawling. Clear one of those floors.",
                    "A satchel of my chisels went down a grate in {town} and ended up somewhere below the sewers. Find it.",
                    "Grubb the Ratcatcher went down to check the old stonework under {town} and hasn't come back. Go find him.",
                    "Pip was watching me work, chased a cat, and vanished into the sewers under {town}. Please bring the child back.")),
            Map.entry("tavern", List.of(
                    "Every night someone swears they've seen something crawl out of the sewers under {town}. Go thin them out -- drinks are on me.",
                    "Old drinkers talk about a level below the sewers of {town}. Clear one of its floors and you'll have a story worth telling here.",
                    "A traveller's satchel went down the drain out back and washed far below the sewers of {town}. They'll pay well for it.",
                    "Grubb the Ratcatcher bet the whole bar he'd go deeper under {town} than anyone. He hasn't come back to collect.",
                    "Pip, who carries mugs for me, chased a cat into the sewers under {town}. Find the child before the dark does.")),
            Map.entry("mineshaft", List.of(
                    "My shaft broke into the sewers under {town}, and now things are crawling into it. Thin them out.",
                    "We broke through to a level below the sewers of {town}. Nobody's going back down until a floor's cleared.",
                    "A satchel of blasting caps fell down a crack into the depths below the sewers of {town}. That can't stay down there.",
                    "Grubb the Ratcatcher went down my shaft into the sewers under {town} chasing something big. He hasn't come back.",
                    "Pip snuck into the mine, slipped through into the sewers under {town}, and is lost down there. Bring the child back.")));

    private static final List<String> DEFAULT = List.of(
            "Things have been crawling up out of the sewers under {town}. Go down there and thin them out.",
            "There's a way down beneath the sewers of {town}, and nobody's been brave enough to see what's there. Clear one of the floors below.",
            "A satchel went down a drain in {town} and ended up somewhere far below the sewers. Bring it back.",
            "Grubb the Ratcatcher went into the sewers under {town} after something big and hasn't come back up. Find him.",
            "Little Pip chased a cat into the sewers under {town} and wandered far too deep. Find the child and lead them back up.");

    private static final List<Identifier> ORDER = List.of(SewerQuests.CULL, SewerQuests.CLEAR_FLOOR, SewerQuests.RETRIEVE,
            SewerQuests.FIND, SewerQuests.RESCUE);

    private static final int MAX_TITLE_LENGTH = 40;
    private static final int MAX_DESCRIPTION_LENGTH = 320;

    private SewerQuestText() {
    }

    public static boolean isSewerQuest(Identifier questId) {
        return ORDER.contains(questId);
    }

    /** The template wording for {@code questId} from a plot of {@code zoneTypeId} in {@code town}. */
    public static Text template(Identifier questId, String zoneTypeId, String town) {
        int index = ORDER.indexOf(questId);
        List<String> lines = BY_PROFESSION.getOrDefault(professionKey(zoneTypeId), DEFAULT);
        String description = (index < 0 ? DEFAULT.get(0) : lines.get(index)).replace("{town}", town == null ? "town" : town);
        return new Text(TITLES.getOrDefault(questId, "Trouble Below"), description);
    }

    /** "blueprynts:farm" -> "farm"; anything unknown -> the default wording. */
    private static String professionKey(String zoneTypeId) {
        if (zoneTypeId == null) {
            return "";
        }
        int colon = zoneTypeId.indexOf(':');
        return colon < 0 ? zoneTypeId : zoneTypeId.substring(colon + 1);
    }

    /**
     * Asks Nuclyus' LLM (if configured) for a rewrite of {@code template} and, when a usable answer
     * arrives, hands it to {@code apply} on the server thread. Never blocks the server; does nothing
     * when no LLM is configured or the answer fails validation.
     */
    public static void requestLlmRewrite(MinecraftServer server, Identifier questId, String zoneTypeId, String town, Text template,
                                         java.util.function.Consumer<Text> apply) {
        if (!net.neoforged.fml.ModList.get().isLoaded("nuclyus")) {
            return;
        }
        boolean configured;
        try {
            configured = com.github.cerealklla.nuclyus.api.Nuclyus.isLlmConfigured();
        } catch (RuntimeException | LinkageError e) {
            return;
        }
        if (!configured) {
            return;
        }
        String system = "You write short quest text for a medieval fantasy Minecraft town. Reply with exactly two lines:\n"
                + "TITLE: <at most 5 words>\nDESCRIPTION: <one or two sentences, spoken by the quest giver>\n"
                + "Keep the same task. Never mention numbers, counts or rewards. No other text.";
        String user = "Quest giver: " + (zoneTypeId == null ? "a townsperson" : professionKey(zoneTypeId).replace('_', ' '))
                + " in the town of " + town + ".\nTask: " + template.description()
                + "\nCurrent title: " + template.title() + "\nRewrite the title and description in this giver's own voice.";
        CompletableFuture.supplyAsync(() -> {
            try {
                return com.github.cerealklla.nuclyus.api.Nuclyus.chat(system, java.util.Collections.emptyList(), user);
            } catch (Exception e) {
                return null;
            }
        }).thenAccept(reply -> parse(reply).ifPresent(text -> server.execute(() -> apply.accept(text))));
    }

    static Optional<Text> parse(String reply) {
        if (reply == null) {
            return Optional.empty();
        }
        String title = null;
        String description = null;
        for (String line : reply.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.regionMatches(true, 0, "TITLE:", 0, 6)) {
                title = trimmed.substring(6).trim();
            } else if (trimmed.regionMatches(true, 0, "DESCRIPTION:", 0, 12)) {
                description = trimmed.substring(12).trim();
            }
        }
        if (title == null || description == null) {
            return Optional.empty();
        }
        title = stripQuotes(title);
        description = stripQuotes(description);
        if (title.isEmpty() || description.isEmpty() || title.length() > MAX_TITLE_LENGTH || description.length() > MAX_DESCRIPTION_LENGTH
                || (title + description).chars().anyMatch(Character::isDigit)
                || (title + description).indexOf('\u001F') >= 0) {
            return Optional.empty();
        }
        return Optional.of(new Text(title, description));
    }

    private static String stripQuotes(String s) {
        String t = s.strip();
        if (t.length() >= 2 && (t.startsWith("\"") && t.endsWith("\"") || t.startsWith("*") && t.endsWith("*"))) {
            t = t.substring(1, t.length() - 1).strip();
        }
        return t;
    }
}
