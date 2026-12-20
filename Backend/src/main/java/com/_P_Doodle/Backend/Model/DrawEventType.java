package com._P_Doodle.Backend.Model;

public enum DrawEventType {
    START,
    MOVE,
    END,
    CLEAR,
    UNDO,
    /** A batch of finished strokes belonging to one stencil. */
    STROKES
}
