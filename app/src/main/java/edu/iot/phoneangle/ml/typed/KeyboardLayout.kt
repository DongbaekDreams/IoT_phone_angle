package edu.iot.phoneangle.ml.typed

import edu.iot.phoneangle.data.TouchLabel

// ---------------------------------------------------------------------------------------------
// BEGINNER NOTES (Kotlin basics used in this file)
//  - `package` : the "folder name" of this code. `import` : borrow code from another file.
//  - `object X { }` : a *singleton* - exactly one shared instance, used as `KeyboardLayout.keys`.
//  - `const val` : a constant number that can never change.  `val` : a variable assigned once.
//  - `Float` : a decimal number (the trailing `f` in `0.1f` means "this is a Float").
//  - `List<Key>` : an ordered collection of Key items.  `Map<String, Key>` : a dictionary lookup.
//  - `data class` : a small bag of named fields (Kotlin auto-generates equals/toString for it).
//  - `fun name(args): ReturnType { }` : a function. `fun f(x) = expr` is a one-line shorthand.
//  - `x?.y` / `Key?` : the `?` means "might be null (missing)".
// ---------------------------------------------------------------------------------------------

/**
 * QWERTY geometry in keyboard-normalized coordinates (x: 0..1 left→right, y: 0..1 top→bottom).
 * The in-app training keyboard draws exactly this layout, and it is close to Gboard / Samsung
 * portrait layouts, so tap positions learned on one phone mean the same thing on another.
 *
 * PLAIN ENGLISH: this file is the "map" of the on-screen keyboard. Every key has a centre point
 * (cx, cy) and a width, all expressed as fractions of the keyboard (0 = left/top, 1 = right/bottom)
 * so the layout does not depend on the phone's screen size.
 *
 * SAFE TO EDIT: the row strings (ROW_1..3), the Row-4 key positions, and the letter-frequency
 * table at the bottom. If you change the layout here, the training keyboard UI changes with it
 * and previously trained models will no longer match (retrain after editing).
 */
object KeyboardLayout {

    /** Number of key rows (3 letter rows + 1 bottom row with space/enter). */
    const val ROWS = 4
    /** Width of one normal letter key (10 keys across the top row => 0.1 each). */
    const val KEY_W = 0.1f
    /** Height of one row as a fraction of the keyboard (1/4 = 0.25). */
    const val KEY_H = 1f / ROWS

    /**
     * One key: its [label] (e.g. "a", or a special name for space/enter/backspace),
     * centre x ([cx]) and centre y ([cy]) in 0..1 coordinates, and its [width].
     */
    data class Key(val label: String, val cx: Float, val cy: Float, val width: Float)

    // The letters of each keyboard row, left to right. `private` = only usable inside this file.
    private val ROW_1 = "qwertyuiop"
    private val ROW_2 = "asdfghjkl"
    private val ROW_3 = "zxcvbnm"

    /**
     * Every key on the keyboard, built once when the app starts.
     * `buildList { ... add(...) ... }` creates a list by calling `add` for each item.
     * `forEachIndexed { i, c -> ... }` loops over a string: `i` = position (0,1,2...), `c` = character.
     * The x formula `(i + offset) * KEY_W` puts key number i at that column; the offset shifts
     * the row sideways (row 1 starts at the edge, row 2 is indented half a key, row 3 a full key).
     */
    val keys: List<Key> = buildList {
        ROW_1.forEachIndexed { i, c -> add(Key(c.toString(), (i + 0.5f) * KEY_W, rowY(0), KEY_W)) }
        ROW_2.forEachIndexed { i, c -> add(Key(c.toString(), (i + 1.0f) * KEY_W, rowY(1), KEY_W)) }
        // Row 3: 1.5-wide shift on the left, z..m, 1.5-wide backspace on the right.
        ROW_3.forEachIndexed { i, c -> add(Key(c.toString(), (i + 2.0f) * KEY_W, rowY(2), KEY_W)) }
        add(Key(TouchLabel.KEY_BACKSPACE, 0.925f, rowY(2), 0.15f))
        // Row 4 (Gboard-style): ?123 | , | space | . | enter/search.
        // (The ?123 key at the far left is not modelled, so there is no entry for it.)
        add(Key(",", 0.2f, rowY(3), 0.1f))
        add(Key(TouchLabel.KEY_SPACE, 0.5f, rowY(3), 0.5f))
        add(Key(".", 0.8f, rowY(3), 0.1f))
        add(Key(TouchLabel.KEY_ENTER, 0.925f, rowY(3), 0.15f))
    }

    /** Quick dictionary: label text -> Key. `associateBy { it.label }` builds it from the list. */
    private val byLabel: Map<String, Key> = keys.associateBy { it.label }

    /** Vertical centre (0..1) of a row; row 0 is the top row. */
    fun rowY(row: Int): Float = (row + 0.5f) * KEY_H

    /** Find a key by its label (case-insensitive). Returns null if there is no such key. */
    fun key(label: String): Key? = byLabel[label.lowercase()]

    /** Key centres for a typed string; unknown characters are dropped. */
    // `mapNotNull` = convert each character to a Key, silently skipping the ones that give null.
    fun path(word: String): List<Key> = word.lowercase().mapNotNull { key(it.toString()) }

    /** Nearest key to a normalized position (row first, then column). */
    fun keyAt(x: Float, y: Float): Key {
        // Which row does y fall in? Divide, drop the decimals, and clamp to a valid row number.
        val row = (y / KEY_H).toInt().coerceIn(0, ROWS - 1)
        val rowY = rowY(row)
        // Among keys in that row, pick the one whose centre is closest horizontally.
        return keys.filter { it.cy == rowY }.minBy { kotlin.math.abs(it.cx - x) }
    }

    /**
     * Rough English letter frequencies for the background ("any other query") model.
     * Space / enter / backspace / '.' get small fixed shares.
     *
     * SAFE TO EDIT: the numbers below are relative weights (they are normalized to sum to 1
     * at the end), so only their ratios matter. Bigger = that key is assumed more common.
     */
    // `by lazy` = compute this only the first time it is needed, then remember the result.
    val backgroundPrior: Map<String, Float> by lazy {
        val freq = mapOf(
            "e" to 12.0f, "t" to 9.1f, "a" to 8.2f, "o" to 7.5f, "i" to 7.0f, "n" to 6.7f,
            "s" to 6.3f, "h" to 6.1f, "r" to 6.0f, "d" to 4.3f, "l" to 4.0f, "c" to 2.8f,
            "u" to 2.8f, "m" to 2.4f, "w" to 2.4f, "f" to 2.2f, "g" to 2.0f, "y" to 2.0f,
            "p" to 1.9f, "b" to 1.5f, "v" to 1.0f, "k" to 0.8f, "j" to 0.15f, "x" to 0.15f,
            "q" to 0.1f, "z" to 0.07f,
            TouchLabel.KEY_SPACE to 6f, TouchLabel.KEY_BACKSPACE to 2f,
            TouchLabel.KEY_ENTER to 2f, "." to 1f, "," to 0.5f,
        )
        // Divide every weight by the total so they become probabilities that add up to 1.
        val total = freq.values.sum()
        freq.mapValues { it.value / total }
    }
}
