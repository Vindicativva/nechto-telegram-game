package ru.nechto.model;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Условия завершения партии и определения победителей согласно п. 4.2.9 ТЗ.
 */
@Schema(description = "Условие победы, приведшее к завершению партии")
public enum VictoryCondition {
    @Schema(description = "Нечто уничтожено или выбыло из игры — победа Людей")
    THE_THING_ELIMINATED,

    @Schema(description = "Все выжившие игроки заражены — совместная победа Нечто и Заражённых")
    ALL_SURVIVORS_INFECTED,

    @Schema(description = "Нечто осталось единственным выжившим игроком — единоличная победа Нечто")
    THE_THING_LAST_SURVIVOR
}
