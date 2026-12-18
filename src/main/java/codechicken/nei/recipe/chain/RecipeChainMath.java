package codechicken.nei.recipe.chain;

import java.util.AbstractMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import net.minecraft.init.Blocks;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import codechicken.nei.ItemStackAmount;
import codechicken.nei.ItemStackSet;
import codechicken.nei.NEIClientUtils;
import codechicken.nei.bookmark.BookmarkItem;
import codechicken.nei.bookmark.BookmarkItem.BookmarkItemType;
import codechicken.nei.recipe.Recipe;
import codechicken.nei.recipe.Recipe.RecipeId;
import codechicken.nei.recipe.Recipe.RecipeIngredient;
import codechicken.nei.recipe.StackInfo;

public class RecipeChainMath {

    protected static class ContainerItemResult {

        public ItemStack stack;
        public ItemStack containerItem;
        public long leftSteps;

        public ContainerItemResult(ItemStack stack, long leftSteps, ItemStack containerItem) {
            this.stack = stack;
            this.leftSteps = leftSteps;
            this.containerItem = containerItem;
        }
    }

    private static final ItemStack ROOT_ITEM = new ItemStack(Blocks.fire);
    private static final RecipeId ROOT_RECIPE_ID = RecipeId
            .of(ROOT_ITEM, "recipe-autocrafting", Collections.emptyList());

    public final Map<RecipeId, Long> outputRecipes = new HashMap<>();

    public final List<BookmarkItem> initialItems = new ArrayList<>();
    public final List<BookmarkItem> recipeIngredients = new ArrayList<>();
    public final List<BookmarkItem> recipeResults = new ArrayList<>();

    protected final Map<RecipeId, List<BookmarkItem>> ingredientsByRecipe = new HashMap<>();
    protected final Map<RecipeId, List<BookmarkItem>> resultsByRecipe = new HashMap<>();

    public final Map<BookmarkItem, BookmarkItem> preferredItems = new HashMap<>();

    public final Map<BookmarkItem, Long> requiredAmount = new HashMap<>();

    public final List<ItemStack> containerItemsCrafting = new ArrayList<>();
    public final List<ItemStack> containerItemsInventory = new ArrayList<>();

    private final List<ItemStack> containerItemsBlacklist = new ArrayList<>();

    // permutation key -> positions in recipeResults (non-empty results only); reset with the recipe index
    private Map<String, List<Integer>> resultsByPermutation = null;
    private final Map<BookmarkItem, List<BookmarkItem>> producerCandidates = new IdentityHashMap<>();

    // permutation key -> positions in initialItems; reset on every refresh (callers replace initialItems freely)
    private Map<String, List<Integer>> initialByPermutation = null;
    private final Map<BookmarkItem, List<BookmarkItem>> initialCandidates = new IdentityHashMap<>();

    /**
     * What the constructor works out from the chain's shape: which recipes become output recipes (in the order they
     * went into {@link #outputRecipes}) and which of those also feed another recipe. Every bookmark of a recipe is
     * saved with its own RecipeId, and the search for output recipes is by far the slowest part of a chain with a few
     * hundred recipes. It only depends on the items and on whether each recipe's multiplier is 0, 1 or more, so a
     * caller that knows none of that changed can pass the previous structure back and skip the search.
     */
    public static final class Structure {

        /** Position in recipeResults of one result per output recipe, in outputRecipes insertion order. */
        private final int[] outputResults;
        /** Same order: true if that output recipe also feeds another recipe (its multiplier counts one higher). */
        private final boolean[] inMiddle;

        private Structure(int[] outputResults, boolean[] inMiddle) {
            this.outputResults = outputResults;
            this.inMiddle = inMiddle;
        }
    }

    private Structure structure;

    protected RecipeChainMath(List<BookmarkItem> recipeItems, Set<RecipeId> collapsedRecipes) {
        this(recipeItems, collapsedRecipes, null);
    }

    protected RecipeChainMath(List<BookmarkItem> recipeItems, Set<RecipeId> collapsedRecipes, Structure known) {
        final Map<RecipeId, Long> multipliers = new HashMap<>();
        // Bookmarks of one recipe carry equal but separate RecipeIds, and RecipeId.equals compares every ingredient
        // stack with its NBT. One shared instance per recipe turns the many map lookups below into identity checks.
        final Map<RecipeId, RecipeId> sharedIds = new HashMap<>();

        for (BookmarkItem item : recipeItems) {
            final BookmarkItem copy;
            boolean result = false;

            if (item.recipeId == null || item.type == BookmarkItemType.ITEM) {
                copy = item.copy();
                this.initialItems.add(copy);
            } else if (item.type == BookmarkItemType.INGREDIENT) {
                copy = item.copyWithMultiplier(0);
                this.recipeIngredients.add(copy);
            } else {
                copy = item.copyWithMultiplier(0);
                this.recipeResults.add(copy);
                result = true;
            }

            if (copy.recipeId != null) {
                copy.recipeId = sharedIds.computeIfAbsent(copy.recipeId, id -> id);
            }

            if (result) {
                multipliers.put(
                        copy.recipeId,
                        Math.max(multipliers.getOrDefault(copy.recipeId, 0L), item.getMultiplier()));
            }
        }

        rebuildRecipeIndex();

        if (known != null && applyStructure(known, multipliers)) {
            return;
        }

        findOutputRecipes(multipliers, collapsedRecipes);
        this.structure = exportStructure();
    }

    /** The output recipes and middle flags this chain ended up with, to pass to the next chain of the same shape. */
    public Structure getStructure() {
        return this.structure;
    }

    private Structure exportStructure() {
        final Map<RecipeId, Integer> resultPosition = new HashMap<>();

        for (int i = 0; i < this.recipeResults.size(); i++) {
            resultPosition.putIfAbsent(this.recipeResults.get(i).recipeId, i);
        }

        final Set<RecipeId> middleRecipes = collectMiddleRecipes(this.preferredItems);
        final int[] outputResults = new int[this.outputRecipes.size()];
        final boolean[] inMiddle = new boolean[this.outputRecipes.size()];
        int index = 0;

        for (RecipeId recipeId : this.outputRecipes.keySet()) {
            final Integer position = resultPosition.get(recipeId);

            if (position == null) {
                return null;
            }

            outputResults[index] = position;
            inMiddle[index] = middleRecipes.contains(recipeId);
            index++;
        }

        return new Structure(outputResults, inMiddle);
    }

    /**
     * Fills outputRecipes from a structure found for a chain of the same shape, with the current multipliers. Same
     * values as the full search gives: a recipe that feeds another counts one higher, as in its last loop.
     */
    private boolean applyStructure(Structure known, Map<RecipeId, Long> multipliers) {

        for (int position : known.outputResults) {
            if (position < 0 || position >= this.recipeResults.size()) {
                return false;
            }
        }

        // Keys go in in the same order as the search put them, so the HashMap iterates them in the same order and
        // refresh() walks the output recipes exactly as it would have.
        for (int i = 0; i < known.outputResults.length; i++) {
            final RecipeId recipeId = this.recipeResults.get(known.outputResults[i]).recipeId;
            final long multiplier = multipliers.getOrDefault(recipeId, 0L);
            this.outputRecipes.put(recipeId, known.inMiddle[i] ? Math.max(0, multiplier - 1) : multiplier);
        }

        this.structure = known;
        return true;
    }

    private void findOutputRecipes(Map<RecipeId, Long> multipliers, Set<RecipeId> collapsedRecipes) {

        for (Map.Entry<RecipeId, Long> entry : multipliers.entrySet()) {
            if (entry.getValue() > 1 || collapsedRecipes.contains(entry.getKey())) {
                collectPreferredItems(entry.getKey(), this.preferredItems, new HashSet<>());
                removeLoop(entry.getKey(), this.preferredItems, new HashSet<>());
                this.outputRecipes.put(entry.getKey(), entry.getValue());
            }
        }

        while (true) {
            OverlayMap maxReference = null;
            RecipeId maxRecipeId = null;
            long maxMultiplier = 0;
            int maxDepth = 0;
            final Set<RecipeId> middleRecipes = collectMiddleRecipes(this.preferredItems);

            for (Map.Entry<RecipeId, Long> entry : multipliers.entrySet()) {
                final RecipeId recipeId = entry.getKey();
                if (!this.outputRecipes.containsKey(recipeId) && !middleRecipes.contains(recipeId)) {
                    // A view over preferredItems that keeps this candidate's changes to itself. Copying the
                    // whole map per candidate cost millions of entry copies on a chain of a few hundred recipes.
                    final OverlayMap references = new OverlayMap(this.preferredItems);
                    collectPreferredItems(recipeId, references, new HashSet<>());
                    removeLoop(recipeId, references, new HashSet<>());
                    final int depth = getMaxDepth(recipeId, references);

                    if (maxDepth < depth || maxDepth == depth && entry.getValue() > maxMultiplier) {
                        maxMultiplier = entry.getValue();
                        maxReference = references;
                        maxRecipeId = recipeId;
                        maxDepth = depth;
                    }
                }
            }

            if (maxReference == null || maxReference.isEmpty()) {
                break;
            }

            // Same as putAll of a full copy: base entries are put back unchanged, and a base entry the candidate
            // dropped stays, since putAll never removes. Only the candidate's own new entries change the map.
            this.preferredItems.putAll(maxReference.added);
            this.outputRecipes.put(maxRecipeId, multipliers.get(maxRecipeId));
        }

        final Set<RecipeId> middleRecipes = collectMiddleRecipes(this.preferredItems);

        for (Map.Entry<RecipeId, Long> entry : multipliers.entrySet()) {
            final RecipeId recipeId = entry.getKey();
            final boolean isOutputRecipe = this.outputRecipes.containsKey(recipeId);
            final boolean recipeInMiddle = middleRecipes.contains(recipeId);

            if (!isOutputRecipe && !recipeInMiddle) {
                this.outputRecipes.put(recipeId, entry.getValue());
            } else if (isOutputRecipe && recipeInMiddle) {
                this.outputRecipes.put(recipeId, Math.max(0, entry.getValue() - 1));
            }
        }

    }

    /**
     * preferredItems as one candidate recipe would see it: reads fall through to the shared map, writes and removals
     * stay here. Removals only ever hide entries of the shared map from this view, they never touch the shared map.
     */
    private static final class OverlayMap extends AbstractMap<BookmarkItem, BookmarkItem> {

        private final Map<BookmarkItem, BookmarkItem> base;
        final Map<BookmarkItem, BookmarkItem> added = new HashMap<>();
        private final Set<BookmarkItem> hidden = new HashSet<>();

        OverlayMap(Map<BookmarkItem, BookmarkItem> base) {
            this.base = base;
        }

        @Override
        public BookmarkItem get(Object key) {
            final BookmarkItem value = this.added.get(key);

            if (value != null || this.added.containsKey(key)) {
                return value;
            }

            return this.hidden.contains(key) ? null : this.base.get(key);
        }

        @Override
        public boolean containsKey(Object key) {
            return this.added.containsKey(key) || !this.hidden.contains(key) && this.base.containsKey(key);
        }

        @Override
        public BookmarkItem put(BookmarkItem key, BookmarkItem value) {
            final BookmarkItem previous = get(key);
            this.added.put(key, value);
            return previous;
        }

        @Override
        public BookmarkItem remove(Object key) {
            final BookmarkItem previous = get(key);
            this.added.remove(key);

            if (key instanceof BookmarkItem && this.base.containsKey(key)) {
                this.hidden.add((BookmarkItem) key);
            }

            return previous;
        }

        @Override
        public boolean isEmpty() {
            return size() == 0;
        }

        @Override
        public int size() {
            int size = this.base.size() - this.hidden.size();

            for (BookmarkItem key : this.added.keySet()) {
                if (!this.base.containsKey(key) || this.hidden.contains(key)) {
                    size++;
                }
            }

            return size;
        }

        @Override
        public Set<Map.Entry<BookmarkItem, BookmarkItem>> entrySet() {
            final Map<BookmarkItem, BookmarkItem> merged = new HashMap<>(this.base);
            merged.keySet().removeAll(this.hidden);
            merged.putAll(this.added);
            return merged.entrySet();
        }
    }

    private static Set<RecipeId> collectMiddleRecipes(Map<BookmarkItem, BookmarkItem> preferredItems) {
        final Set<RecipeId> middleRecipes = new HashSet<>();

        for (BookmarkItem resItem : preferredItems.values()) {
            middleRecipes.add(resItem.recipeId);
        }

        return middleRecipes;
    }

    private static Map<String, List<Integer>> indexByPermutation(List<BookmarkItem> items, boolean skipEmptyFactor) {
        final Map<String, List<Integer>> index = new HashMap<>();

        for (int i = 0; i < items.size(); i++) {
            final BookmarkItem item = items.get(i);

            if (!skipEmptyFactor || !item.emptyFactor()) {
                for (String key : item.permutations.keySet()) {
                    index.computeIfAbsent(key, k -> new ArrayList<>()).add(i);
                }
            }
        }

        return index;
    }

    /**
     * Items of {@code items} that share at least one permutation with {@code ingrItem} (same as
     * {@code item.containsItems(ingrItem)}), in their original list order.
     */
    private static List<BookmarkItem> lookupByPermutation(Map<String, List<Integer>> index, List<BookmarkItem> items,
            BookmarkItem ingrItem) {
        final Set<Integer> positions = new TreeSet<>();

        for (String key : ingrItem.permutations.keySet()) {
            final List<Integer> found = index.get(key);

            if (found != null) {
                positions.addAll(found);
            }
        }

        if (positions.isEmpty()) {
            return Collections.emptyList();
        }

        final List<BookmarkItem> result = new ArrayList<>(positions.size());

        for (int position : positions) {
            result.add(items.get(position));
        }

        return result;
    }

    private List<BookmarkItem> getProducerCandidates(BookmarkItem ingrItem) {
        List<BookmarkItem> candidates = this.producerCandidates.get(ingrItem);

        if (candidates == null) {
            if (this.resultsByPermutation == null) {
                this.resultsByPermutation = indexByPermutation(this.recipeResults, true);
            }

            candidates = lookupByPermutation(this.resultsByPermutation, this.recipeResults, ingrItem);
            this.producerCandidates.put(ingrItem, candidates);
        }

        return candidates;
    }

    private List<BookmarkItem> getInitialCandidates(BookmarkItem ingrItem) {
        List<BookmarkItem> candidates = this.initialCandidates.get(ingrItem);

        if (candidates == null) {
            if (this.initialByPermutation == null) {
                this.initialByPermutation = indexByPermutation(this.initialItems, false);
            }

            candidates = lookupByPermutation(this.initialByPermutation, this.initialItems, ingrItem);
            this.initialCandidates.put(ingrItem, candidates);
        }

        return candidates;
    }

    private void rebuildRecipeIndex() {
        this.ingredientsByRecipe.clear();
        this.resultsByRecipe.clear();
        this.resultsByPermutation = null;
        this.producerCandidates.clear();

        for (BookmarkItem item : this.recipeIngredients) {
            this.ingredientsByRecipe.computeIfAbsent(item.recipeId, k -> new ArrayList<>()).add(item);
        }

        for (BookmarkItem item : this.recipeResults) {
            this.resultsByRecipe.computeIfAbsent(item.recipeId, k -> new ArrayList<>()).add(item);
        }
    }

    private void collectPreferredItems(RecipeId recipeId, Map<BookmarkItem, BookmarkItem> preferredItems,
            Set<RecipeId> visited) {

        visited.add(recipeId);

        for (BookmarkItem ingrItem : this.ingredientsByRecipe.getOrDefault(recipeId, Collections.emptyList())) {
            if (!ingrItem.emptyFactor() && !preferredItems.containsKey(ingrItem)) {
                BookmarkItem activeItem = null;
                BookmarkItem prefItem = null;

                for (BookmarkItem item : getProducerCandidates(ingrItem)) {
                    if (!visited.contains(item.recipeId)) {

                        if ((activeItem == null || item.getAmount(1) > activeItem.getAmount(1)) && NEIClientUtils
                                .areStacksSameTypeCraftingWithNBT(ingrItem.itemStack, item.itemStack)) {
                            activeItem = item;
                        } else if (prefItem == null || item.getAmount(1) > prefItem.getAmount(1)) {
                            prefItem = item;
                        }

                    }
                }

                if (activeItem != null) {
                    prefItem = activeItem;
                }

                if (prefItem != null) {
                    preferredItems.put(ingrItem, prefItem);
                    collectPreferredItems(prefItem.recipeId, preferredItems, visited);
                }
            }
        }

        visited.remove(recipeId);
    }

    private int getMaxDepth(RecipeId recipeId, Map<BookmarkItem, BookmarkItem> preferredItems) {
        return getMaxDepth(recipeId, preferredItems, new HashMap<>());
    }

    private int getMaxDepth(RecipeId recipeId, Map<BookmarkItem, BookmarkItem> preferredItems,
            Map<RecipeId, Integer> memo) {
        final Integer cached = memo.get(recipeId);

        if (cached != null) {
            return cached;
        }

        int maxDepth = 0;

        for (BookmarkItem ingrItem : this.ingredientsByRecipe.getOrDefault(recipeId, Collections.emptyList())) {
            if (!ingrItem.emptyFactor()) {
                final BookmarkItem prefItem = preferredItems.get(ingrItem);

                if (prefItem != null) {
                    maxDepth = Math.max(maxDepth, getMaxDepth(prefItem.recipeId, preferredItems, memo) + 1);
                }
            }
        }

        memo.put(recipeId, maxDepth);
        return maxDepth;
    }

    private void removeLoop(RecipeId recipeId, Map<BookmarkItem, BookmarkItem> preferredItems, Set<RecipeId> visited) {
        visited.add(recipeId);

        for (BookmarkItem ingrItem : this.ingredientsByRecipe.getOrDefault(recipeId, Collections.emptyList())) {
            if (!ingrItem.emptyFactor() && preferredItems.containsKey(ingrItem)) {
                BookmarkItem prefItem = preferredItems.get(ingrItem);

                if (visited.contains(prefItem.recipeId)) {
                    preferredItems.remove(ingrItem);
                } else {
                    removeLoop(prefItem.recipeId, preferredItems, visited);
                }

            }
        }

        visited.remove(recipeId);
    }

    private List<RecipeId> getOutputRecipeProcessingOrder() {

        if (this.outputRecipes.size() <= 1) {
            return new ArrayList<>(this.outputRecipes.keySet());
        }

        final Map<RecipeId, Set<RecipeId>> dependents = new HashMap<>();
        final Map<RecipeId, Integer> inDegree = new HashMap<>();

        for (RecipeId recipeId : this.outputRecipes.keySet()) {
            inDegree.put(recipeId, 0);
        }

        for (RecipeId recipeId : this.outputRecipes.keySet()) {
            final Set<RecipeId> dependencies = new HashSet<>();
            collectBoxDependencies(recipeId, recipeId, dependencies, new HashSet<>());
            dependents.put(recipeId, dependencies);

            for (RecipeId dependency : dependencies) {
                inDegree.merge(dependency, 1, Integer::sum);
            }
        }

        final List<RecipeId> order = new ArrayList<>();
        final ArrayDeque<RecipeId> queue = new ArrayDeque<>();

        for (RecipeId recipeId : this.outputRecipes.keySet()) {
            if (inDegree.get(recipeId) == 0) {
                queue.add(recipeId);
            }
        }

        while (!queue.isEmpty()) {
            final RecipeId recipeId = queue.poll();
            order.add(recipeId);

            for (RecipeId dependency : dependents.getOrDefault(recipeId, Collections.emptySet())) {
                if (inDegree.merge(dependency, -1, Integer::sum) == 0) {
                    queue.add(dependency);
                }
            }
        }

        if (order.size() != this.outputRecipes.size()) {
            for (RecipeId recipeId : this.outputRecipes.keySet()) {
                if (!order.contains(recipeId)) {
                    order.add(recipeId);
                }
            }
        }

        return order;
    }

    private void collectBoxDependencies(RecipeId boxId, RecipeId currentRecipeId, Set<RecipeId> dependencies,
            Set<RecipeId> visited) {

        if (!visited.add(currentRecipeId)) {
            return;
        }

        for (BookmarkItem ingrItem : this.ingredientsByRecipe.getOrDefault(currentRecipeId, Collections.emptyList())) {
            if (ingrItem.emptyFactor()) {
                continue;
            }

            final BookmarkItem prefItem = this.preferredItems.get(ingrItem);
            if (prefItem == null) {
                continue;
            }

            if (this.outputRecipes.containsKey(prefItem.recipeId) && !prefItem.recipeId.equals(boxId)) {
                dependencies.add(prefItem.recipeId);
            } else {
                collectBoxDependencies(boxId, prefItem.recipeId, dependencies, visited);
            }
        }

        // visited is not cleared on the way back: the result is a set of reachable output recipes, which is the same
        // whichever path reaches a recipe first, and walking every path again blew up on large shared sub-chains
    }

    public RecipeId createMasterRoot() {
        final List<BookmarkItem> rootIngredients = new ArrayList<>();

        for (BookmarkItem item : this.recipeResults) {
            if (this.outputRecipes.containsKey(item.recipeId) && !ROOT_RECIPE_ID.equals(item.recipeId)) {
                final long multiplier = this.outputRecipes.get(item.recipeId);
                final long amount = item.getAmount(multiplier);
                rootIngredients.add(
                        BookmarkItem.builder(-1, item.getItemStack(amount)).factor(item.getStackSize(amount))
                                .permutations(BookmarkItem.Builder.generatePermutations(item.getItemStack(amount)))
                                .recipeId(ROOT_RECIPE_ID).type(BookmarkItemType.INGREDIENT).build());

            }
        }

        this.outputRecipes.clear();
        this.outputRecipes.put(ROOT_RECIPE_ID, 1L);
        this.recipeResults.removeIf(item -> ROOT_RECIPE_ID.equals(item.recipeId));
        this.recipeResults.add(
                BookmarkItem.builder(-1, ROOT_ITEM).factor(1).recipeId(ROOT_RECIPE_ID).type(BookmarkItemType.RESULT)
                        .build());
        this.recipeIngredients.addAll(rootIngredients);
        rebuildRecipeIndex();

        return ROOT_RECIPE_ID;
    }

    public boolean hasMasterRoot() {
        return this.outputRecipes.containsKey(ROOT_RECIPE_ID);
    }

    public static RecipeChainMath of(List<BookmarkItem> chainItems, Set<RecipeId> collapsedRecipes) {
        return new RecipeChainMath(chainItems, collapsedRecipes);
    }

    /**
     * Like {@link #of(List, Set)}, reusing the output recipes found for an earlier chain. Only valid if the items,
     * their order, the collapsed recipes and each recipe's multiplier class (0, 1, more) are all the same; null
     * searches as usual. The result is meant for {@link #refresh()}, which rebuilds preferredItems from the outputs.
     */
    public static RecipeChainMath of(List<BookmarkItem> chainItems, Set<RecipeId> collapsedRecipes, Structure known) {
        return new RecipeChainMath(chainItems, collapsedRecipes, known);
    }

    public static RecipeChainMath of(Recipe recipe, long multiplier) {
        final List<BookmarkItem> chainItems = new ArrayList<>();
        final ItemStack result = recipe.getResult();
        final ItemStackSet ingredients = new ItemStackSet();

        chainItems
                .add(BookmarkItem.builder(-1, result, recipe, BookmarkItemType.RESULT).multiplier(multiplier).build());

        for (RecipeIngredient ingr : recipe.getIngredients()) {
            ingredients.add(ingr.getItemStack());
        }

        for (ItemStack ingrStack : ingredients.values()) {
            chainItems.add(
                    BookmarkItem.builder(-1, ingrStack, recipe, BookmarkItemType.INGREDIENT).multiplier(multiplier)
                            .build());
        }

        return new RecipeChainMath(chainItems, Collections.emptySet());
    }

    public ItemStackAmount getMissedItems() {
        final ItemStackAmount missedItems = new ItemStackAmount();

        for (BookmarkItem item : this.recipeResults) {
            long amount = item.getAmount() - this.requiredAmount.getOrDefault(item, 0L);
            if (amount > 0) {
                missedItems.add(item.getItemStack(amount));
            }
        }

        for (BookmarkItem item : this.recipeIngredients) {
            long amount = this.requiredAmount.containsKey(this.preferredItems.get(item)) ? 0
                    : this.requiredAmount.getOrDefault(item, item.getAmount());
            if (amount > 0) {
                missedItems.add(item.getItemStack(amount));
            }
        }

        for (BookmarkItem item : this.initialItems) {
            if (this.requiredAmount.getOrDefault(item, -1L) == 0) {
                missedItems.add(item.getItemStack());
            }
        }

        return missedItems;
    }

    protected boolean isForeignBoxBoundary(BookmarkItem ingrItem) {
        final BookmarkItem prefItem = this.preferredItems.get(ingrItem);
        return prefItem != null && ingrItem.type != BookmarkItemType.RESULT
                && this.outputRecipes.containsKey(prefItem.recipeId);
    }

    private void resetCalculation() {

        for (BookmarkItem item : this.recipeIngredients) {
            item.multiplier = 0;
        }

        for (BookmarkItem item : this.recipeResults) {
            item.multiplier = 0;
        }

        this.preferredItems.clear();
        this.requiredAmount.clear();
        this.initialByPermutation = null;
        this.initialCandidates.clear();
        this.containerItemsCrafting.clear();
        this.containerItemsInventory.clear();
        this.containerItemsBlacklist.clear();

        for (RecipeId recipeId : this.outputRecipes.keySet()) {
            collectPreferredItems(recipeId, this.preferredItems, new HashSet<>());
            removeLoop(recipeId, this.preferredItems, new HashSet<>());
        }
    }

    public RecipeChainMath refresh() {
        StackInfo.pauseItemDamageSound(true);

        try {
            resetCalculation();

            if (this.outputRecipes.containsKey(ROOT_RECIPE_ID)) {
                for (BookmarkItem ingrItem : this.recipeIngredients) {
                    if (ROOT_RECIPE_ID.equals(ingrItem.recipeId)
                            && ingrItem.itemStack.getItem().hasContainerItem(ingrItem.itemStack)) {
                        this.containerItemsBlacklist.add(ingrItem.itemStack);
                    }
                }
            }

            for (RecipeId recipeId : getOutputRecipeProcessingOrder()) {
                final long prefMultiplier = this.outputRecipes.get(recipeId);

                for (BookmarkItem prefItem : this.resultsByRecipe.getOrDefault(recipeId, Collections.emptyList())) {
                    if (prefItem.emptyFactor()) {
                        continue;
                    }

                    if (prefItem.itemStack.getItem().hasContainerItem(prefItem.itemStack)) {
                        this.containerItemsBlacklist.add(prefItem.itemStack);
                    }

                    this.preferredItems.put(prefItem, prefItem);
                    calculateSuitableRecipe(prefItem, prefMultiplier, new ArrayList<>());
                    this.preferredItems.remove(prefItem);
                }
            }

            for (BookmarkItem prefItem : this.recipeResults) {
                if (!prefItem.emptyFactor() && this.outputRecipes.containsKey(prefItem.recipeId)
                        && this.requiredAmount.containsKey(prefItem)) {
                    final long prefAmount = prefItem.getAmount(this.outputRecipes.get(prefItem.recipeId));
                    this.requiredAmount.put(prefItem, this.requiredAmount.get(prefItem) - prefAmount);
                }
            }
        } finally {
            StackInfo.pauseItemDamageSound(false);
        }

        return this;
    }

    protected void calculateSuitableRecipe(BookmarkItem ingrItem, long ingrMultiplier, List<RecipeId> visited) {
        final BookmarkItem prefItem = this.preferredItems.get(ingrItem);
        long ingrAmount = ingrItem
                .getAmount(ingrMultiplier, prefItem != null ? prefItem.itemStack : ingrItem.itemStack);
        final long requested = ingrAmount;
        long containerAmount = 0;
        long inventoryAmount = 0;

        // calculate existing containers
        if (ingrAmount > 0) {
            for (ItemStack stack : ingrItem.permutations.values()) {
                if (hasContainerItem(stack)) {
                    long stackSize = ingrItem.getStackSize(ingrAmount);
                    long shiftSize = shiftContainerItems(stack, stackSize, this.containerItemsCrafting);

                    if (stackSize != shiftSize) {
                        final long newIngrAmount = shiftSize * ingrItem.fluidCellAmount;
                        containerAmount += ingrAmount - newIngrAmount;
                        if ((ingrAmount = newIngrAmount) == 0) {
                            break;
                        }
                    }

                    stackSize = shiftSize;
                    shiftSize = shiftContainerItems(stack, stackSize, this.containerItemsInventory);

                    if (stackSize != shiftSize) {
                        final long newIngrAmount = shiftSize * ingrItem.fluidCellAmount;
                        inventoryAmount += ingrAmount - newIngrAmount;
                        if ((ingrAmount = newIngrAmount) == 0) {
                            break;
                        }
                    }

                }
            }
        }

        // calculate existing initial items
        if (ingrAmount > 0) {
            for (BookmarkItem item : getInitialCandidates(ingrItem)) {
                final long newIngrAmount = addRequiredAmount(
                        item,
                        ingrAmount,
                        item.getAmount(),
                        this.containerItemsInventory);
                inventoryAmount += ingrAmount - newIngrAmount;
                if ((ingrAmount = newIngrAmount) == 0) {
                    break;
                }
            }
        }

        // shift amount
        final BookmarkItem producer = prefItem != null ? prefItem : ingrItem;
        final long beforeShift = this.requiredAmount.getOrDefault(producer, 0L);

        addRequiredAmount(producer, ingrAmount, Long.MAX_VALUE, this.containerItemsCrafting);

        calculationStepTrigger(
                ingrItem,
                prefItem,
                requested,
                containerAmount,
                inventoryAmount,
                ingrAmount,
                this.requiredAmount.getOrDefault(producer, 0L) - beforeShift);

        if (prefItem != null && !isForeignBoxBoundary(ingrItem) && !visited.contains(prefItem.recipeId)) {
            final long multiplier = Math
                    .max(0, prefItem.getMultiplierFromAmount(this.requiredAmount.get(prefItem)) - prefItem.multiplier);

            if (multiplier > 0) {
                addShift(prefItem.recipeId, multiplier);
                visited.add(prefItem.recipeId);
                prepareIngredients(prefItem.recipeId, multiplier, visited);
                visited.remove(prefItem.recipeId);
            }
        }

    }

    protected void calculationStepTrigger(BookmarkItem ingrItem, BookmarkItem prefItem, long requested,
            long containerAmount, long inventoryAmount, long ingrAmount, long produced) {}

    protected void prepareIngredients(RecipeId recipeId, long multiplier, List<RecipeId> visited) {

        for (BookmarkItem item : this.ingredientsByRecipe.getOrDefault(recipeId, Collections.emptyList())) {
            if (!item.emptyFactor()) {
                calculateSuitableRecipe(item, multiplier, visited);
            }
        }

    }

    protected long addRequiredAmount(BookmarkItem prefItem, long ingrAmount, long maxAmount,
            List<ItemStack> containerItems) {
        long shiftAmount = this.requiredAmount.getOrDefault(prefItem, 0L);

        if (hasContainerItem(prefItem.itemStack)) {
            ItemStack itemStack = prefItem.itemStack;

            while (ingrAmount > 0 && shiftAmount < maxAmount) {
                long multiplier = 1;
                itemStack = itemStack.copy();
                itemStack.stackSize = 1;

                ingrAmount = shiftContainerItems(itemStack, prefItem.getStackSize(ingrAmount), containerItems)
                        * prefItem.fluidCellAmount;

                if (ingrAmount > 0) {
                    long steps = prefItem.getStackSize(ingrAmount);
                    final ContainerItemResult result = getToolsContainerItems(itemStack, steps);

                    if (result.stack == null) {
                        final long stepsPerReplacement = steps - result.leftSteps;
                        multiplier = Math
                                .min(steps / stepsPerReplacement, (maxAmount - shiftAmount) / prefItem.fluidCellAmount);
                        steps -= multiplier * stepsPerReplacement;
                    } else {
                        steps = result.leftSteps;
                    }

                    if (result.containerItem != null) {
                        long stackSize = result.containerItem.stackSize * multiplier;

                        while (stackSize > Integer.MAX_VALUE) {
                            final ItemStack copy = result.containerItem.copy();
                            copy.stackSize = Integer.MAX_VALUE;
                            containerItems.add(copy);
                            stackSize -= copy.stackSize;
                        }

                        result.containerItem.stackSize = (int) stackSize;
                        containerItems.add(result.containerItem);
                    }

                    if (result.stack != null) {
                        containerItems.add(result.stack);
                    }

                    ingrAmount = steps * prefItem.fluidCellAmount;
                }

                shiftAmount += multiplier * prefItem.fluidCellAmount;
            }

        } else {
            long initAmount = Math.min(ingrAmount, maxAmount - shiftAmount);

            shiftAmount += initAmount;
            ingrAmount -= initAmount;
        }

        this.requiredAmount.put(prefItem, shiftAmount);

        return ingrAmount;
    }

    private long shiftContainerItems(ItemStack aStack, long steps, List<ItemStack> containerItems) {
        final int initialSize = containerItems.size();

        for (int i = 0; i < initialSize && steps > 0; i++) {
            ItemStack bStack = containerItems.get(i);

            if (bStack != null && NEIClientUtils.areStacksSameTypeCraftingWithNBT(aStack, bStack)) {
                final ContainerItemResult result = getToolsContainerItems(bStack, steps);

                bStack = result.stack;
                steps = result.leftSteps;

                if (result.containerItem != null) {
                    containerItems.add(result.containerItem);
                }

                containerItems.set(i, bStack);
            }

        }

        containerItems.removeIf(stack -> stack == null);

        return steps;
    }

    protected ContainerItemResult getToolsContainerItems(ItemStack aStack, long steps) {
        final NBTTagCompound tagCompound = aStack.getTagCompound();

        if (tagCompound != null && tagCompound.hasKey("GT.ToolStats")) {
            final int damagePerContainerCraft = getGTToolDamagePerContainerCraft(aStack);

            if (damagePerContainerCraft > 0) {
                final NBTTagCompound toolStats = tagCompound.getCompoundTag("GT.ToolStats");
                final long maxDamage = toolStats.getLong("MaxDamage");
                final long damage = toolStats.getLong("Damage");
                final long leftSteps = (maxDamage - damage + damagePerContainerCraft - 1) / damagePerContainerCraft;
                final long availableSteps = Math.min(steps, Math.max(1, leftSteps));

                steps -= availableSteps;

                if ((damage + availableSteps * damagePerContainerCraft) >= maxDamage || leftSteps <= 0) {
                    aStack = null;
                } else {
                    toolStats.setLong("Damage", damage + availableSteps * damagePerContainerCraft);
                }

                return new ContainerItemResult(aStack, steps, null);
            }

        }

        final Item item = aStack.getItem();

        while (aStack != null && steps > 0) {
            aStack = item.getContainerItem(aStack);

            steps--;

            if (aStack != null && item != aStack.getItem()) {
                return new ContainerItemResult(null, steps, aStack);
            }
        }

        return new ContainerItemResult(aStack, steps, null);
    }

    private int getGTToolDamagePerContainerCraft(ItemStack aStack) {

        try {
            final Object toolStats = aStack.getItem().getClass().getMethod("getToolStats", ItemStack.class)
                    .invoke(aStack.getItem(), aStack);
            return (int) toolStats.getClass().getMethod("getToolDamagePerContainerCraft").invoke(toolStats);
        } catch (Throwable th) {
            th.printStackTrace();
        }

        return 0;
    }

    protected boolean hasContainerItem(ItemStack aStack) {

        if (aStack.getItem().hasContainerItem(aStack)) {

            for (ItemStack bStack : this.containerItemsBlacklist) {
                if (NEIClientUtils.areStacksSameTypeCraftingWithNBT(aStack, bStack)) {
                    return false;
                }
            }

            return true;
        }

        return false;
    }

    private void addShift(RecipeId recipeId, long shift) {
        for (BookmarkItem item : this.ingredientsByRecipe.getOrDefault(recipeId, Collections.emptyList())) {
            item.multiplier += shift;
        }

        for (BookmarkItem item : this.resultsByRecipe.getOrDefault(recipeId, Collections.emptyList())) {
            item.multiplier += shift;
        }
    }

}
