package ru.nechto.model;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Причина выбывания игрока из активной партии (п. 4.1.2.2, 4.2.5.2, 4.2.8 ТЗ).
 */
@Schema(description = "Причина выбытия игрока из партии")
public enum EliminationReason {
    @Schema(description = "Сожжён картой «Огнемёт»")
    FLAMETHROWER,

    @Schema(description = "Накоплено 4 карты «Заражение!» на руке (п. 4.2.8 ТЗ)")
    FOUR_INFECTIONS,

    @Schema(description = "Истёк 5-минутный таймаут переподключения к активной партии (п. 4.1.2.2 ТЗ)")
    DISCONNECT_TIMEOUT
}
