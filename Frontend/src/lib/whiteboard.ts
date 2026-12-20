export type DrawEventType = 'START' | 'MOVE' | 'END' | 'CLEAR' | 'UNDO' | 'SNAPSHOT' | 'STROKES';

/** Tools that produce strokes sent to the server (stored as the stroke's `tool` string). */
export type DrawTool = 'pen' | 'eraser' | 'rectangle' | 'diamond' | 'ellipse' | 'arrow' | 'line';
/** Tools shown in the toolbar; `hand` only moves the view and never sends events. */
export type UiTool = DrawTool | 'hand';
/** Kept for existing imports. */
export type Tool = DrawTool;

export const SHAPE_TOOLS: ReadonlySet<DrawTool> = new Set(['rectangle', 'diamond', 'ellipse', 'arrow', 'line']);

export function isShapeTool(tool: string): boolean {
    return SHAPE_TOOLS.has(tool as DrawTool);
}

export interface Point {
    x: number;
    y: number;
}

export interface StrokeSnapshot {
    strokeId: string;
    userId: string;
    points: Point[];
    color: string;
    thickness: number;
    tool: DrawTool;
}

export interface DrawEvent {
    roomCode: string;
    userId: string;
    eventType: DrawEventType;
    strokeId?: string;
    x?: number;
    y?: number;
    points?: Point[];
    color?: string;
    thickness?: number;
    tool?: DrawTool;
    /** STROKES only: a batch of finished strokes of one stencil. */
    strokes?: StrokeSnapshot[];
    /** STROKES: the stencil the batch belongs to. UNDO: remove this whole stencil. */
    stencilId?: string;
    /** STROKES: true on the stencil's final batch, which makes the server save the board. */
    last?: boolean;
    version?: number;
}

export interface WhiteboardStateResponse {
    roomCode: string;
    version: number;
    strokes: StrokeSnapshot[];
}

/** Server cap on points per event (WhiteboardStateService.MAX_POINTS_PER_EVENT). */
export const MAX_POINTS_PER_EVENT = 1000;
/** Server cap on strokes per STROKES event (WhiteboardStateService.MAX_STROKES_PER_BATCH). */
export const MAX_STROKES_PER_BATCH = 100;
