package ru.nechto.model;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Победившая сторона по итогам игровой партии (п. 4.2.9 ТЗ).
 */
@Schema(description = "Победившая сторона в партии")
public enum WinnerTeam {
    @Schema(description = "Люди")
    HUMANS,

    @Schema(description = "Нечто и Заражённые")
    THE_THING_AND_INFECTED,

    @Schema(description = "Нечто (единолично)")
    THE_THING
}
