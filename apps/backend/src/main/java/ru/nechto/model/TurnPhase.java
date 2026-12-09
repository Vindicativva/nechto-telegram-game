package ru.nechto.model;

/** Фазы хода игрока согласно игровому циклу. */
public enum TurnPhase {
    DRAW_CARD,
    PLAY_OR_DISCARD,
    END_TURN_EXCHANGE,
    AWAITING_DEFENSE,
    AWAITING_SELECTION,
    AWAITING_PANIC,
    GAME_OVER
}
