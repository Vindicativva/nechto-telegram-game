package ru.nechto.exception;

import org.springframework.http.HttpStatus;

public class InvalidGameActionException extends LobbyException {
    public InvalidGameActionException(String message) {
        super(HttpStatus.CONFLICT, "INVALID_GAME_ACTION", message);
    }
}
