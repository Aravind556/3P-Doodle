import type { MaskGrid } from './mask';
import type { Box, Candidate, ClickPoint, Prompt } from './sam2';

/**
 * What the user picked on the photo. SAM2 answers one question about ONE object, so every person or
 * thing is asked for separately and the answers are joined. (Sending the clicks on several people as
 * one question selected the right area in only half of the group photos we measured.)
 *
 * Correcting an object sends its current mask along, so the model adjusts it instead of starting over.
 */
export interface SelectedObject { prompt: Prompt; mask: MaskGrid }
export type Selection = readonly SelectedObject[];
export type Ask = (prompt: Prompt) => Promise<Candidate[]>;

const CLEAR_CLICKS = 3;     // from here on the model ranks its own answers well
const SPOT_RADIUS = 1 / 32; // of the photo's size

/** A click on a person or thing that is not selected yet. */
export async function addClick(selection: Selection, at: ClickPoint, ask: Ask): Promise<Selection> {
    if (selection.some((o) => contains(o.mask, at))) return selection;
    const prompt: Prompt = { points: [at] };
    return [...selection, { prompt, mask: largest(await ask(prompt)) }];
}

/** A click on a part that the nearest selected object is missing. */
export async function extendClick(selection: Selection, at: ClickPoint, ask: Ask): Promise<Selection> {
    if (selection.some((o) => contains(o.mask, at))) return selection;
    const distances = selection.map((o) => distance(o.mask, at));
    const nearest = selection[distances.indexOf(Math.min(...distances))];
    const better = await refine(nearest, at, ask);
    // A part it still leaves out was asked for explicitly, so take it as it is.
    const mask = contains(better.mask, at) ? better.mask
        : withSpot(union(better.mask, smallest(await ask({ points: [at] }))), at, true);
    return selection.map((o) => (o === nearest ? { ...better, mask } : o));
}

/** A click on a part that should not be selected. */
export async function removeClick(selection: Selection, at: ClickPoint, ask: Ask): Promise<Selection> {
    if (!selection.some((o) => contains(o.mask, at))) return selection;
    const next: SelectedObject[] = [];
    for (const object of selection) {
        if (!contains(object.mask, at)) { next.push(object); continue; }
        const better = await refine(object, at, ask);
        const smaller = intersection(object.mask, better.mask); // a Remove click must never add anything
        // If the model keeps the spot, take out a small piece: the click has an effect and the next one a better start.
        const mask = contains(smaller, at) ? withSpot(smaller, at, false) : smaller;
        if (area(mask) > 0) next.push({ ...better, mask });
    }
    return next;
}

/** Asks again with one more click, starting from the mask the object has now. */
async function refine(object: SelectedObject, at: ClickPoint, ask: Ask): Promise<SelectedObject> {
    const prompt = { ...object.prompt, points: [...object.prompt.points, at] };
    const candidates = await ask({ ...prompt, previous: object.mask });
    const clear = prompt.box !== undefined || prompt.points.length >= CLEAR_CLICKS;
    return { prompt, mask: clear ? favourite(candidates) : largest(candidates) };
}

export async function addBox(selection: Selection, box: Box, ask: Ask): Promise<Selection> {
    const prompt: Prompt = { points: [], box };
    const mask = favourite(await ask(prompt));
    return area(mask) > 0 ? [...selection, { prompt, mask }] : selection;
}

export async function removeBox(selection: Selection, box: Box, ask: Ask): Promise<Selection> {
    const found = favourite(await ask({ points: [], box }));
    return selection.map((o) => ({ ...o, mask: without(o.mask, found) })).filter((o) => area(o.mask) > 0);
}

/** Everything selected as one mask, or null if nothing is. */
export function joined(selection: Selection): MaskGrid | null {
    return selection.length === 0 ? null : selection.map((o) => o.mask).reduce(union);
}

// ---------- choosing between SAM2's candidates ----------

// For a single click they are e.g. a shirt, the upper body and the whole person, and the model's
// favourite is often only a part. With a box the question is clear, so there its favourite is best.
const largest = (candidates: Candidate[]) => best(candidates, (c) => area(c.mask));
const smallest = (candidates: Candidate[]) => best(candidates, (c) => -area(c.mask));
const favourite = (candidates: Candidate[]) => best(candidates, (c) => c.score);

function best(candidates: Candidate[], rank: (c: Candidate) => number): MaskGrid {
    return candidates.reduce((a, b) => (rank(b) > rank(a) ? b : a)).mask;
}

// ---------- masks: positive = inside, so the larger score wins a union ----------

const union = (a: MaskGrid, b: MaskGrid) => combine(a, b, Math.max);
const intersection = (a: MaskGrid, b: MaskGrid) => combine(a, b, Math.min);
const without = (a: MaskGrid, b: MaskGrid) => combine(a, b, (x, y) => Math.min(x, -y));

function combine(a: MaskGrid, b: MaskGrid, pick: (x: number, y: number) => number): MaskGrid {
    return { ...a, data: a.data.map((v, i) => pick(v, b.data[i])) };
}

function area(mask: MaskGrid): number {
    let cells = 0;
    for (const v of mask.data) if (v > 0) cells++;
    return cells;
}

/** Squared distance in cells from `p` to the nearest selected cell. */
function distance(mask: MaskGrid, p: { x: number; y: number }): number {
    const x = p.x * mask.width, y = p.y * mask.height;
    let nearest = Infinity;
    mask.data.forEach((v, i) => {
        if (v > 0) nearest = Math.min(nearest, (i % mask.width + 0.5 - x) ** 2 + (Math.floor(i / mask.width) + 0.5 - y) ** 2);
    });
    return nearest;
}

/** Adds (or takes out) a small disc around `p`, so that a click always has an effect. */
function withSpot(mask: MaskGrid, p: { x: number; y: number }, inside: boolean): MaskGrid {
    const inSpot = (i: number) => Math.hypot((i % mask.width + 0.5) / mask.width - p.x, (Math.floor(i / mask.width) + 0.5) / mask.height - p.y) < SPOT_RADIUS;
    return { ...mask, data: mask.data.map((v, i) => (inSpot(i) ? (inside ? 1 : -1) * Math.max(1, Math.abs(v)) : v)) };
}

function cellAt(mask: MaskGrid, p: { x: number; y: number }): number {
    const x = Math.min(mask.width - 1, Math.max(0, Math.floor(p.x * mask.width)));
    const y = Math.min(mask.height - 1, Math.max(0, Math.floor(p.y * mask.height)));
    return y * mask.width + x;
}

const contains = (mask: MaskGrid, p: { x: number; y: number }) => mask.data[cellAt(mask, p)] > 0;
