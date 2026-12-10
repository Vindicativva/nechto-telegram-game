import type { EliminationReason, PlayerRole } from '../types/game'

export const roleLabels: Record<PlayerRole, string> = {
  HUMAN: 'Человек',
  INFECTED: 'Заражённый',
  THE_THING: 'Нечто',
}

export const eliminationLabels: Record<EliminationReason, string> = {
  FLAMETHROWER: 'Атака «Огнемётом»',
  FOUR_INFECTIONS: 'Четыре карты «Заражение!»',
  DISCONNECT_TIMEOUT: 'Истекло время переподключения',
}

export const panicTitles: Readonly<Record<string, string>> = {
  OLD_ROPES: 'Старые верёвки',
  ONE_TWO: 'Раз, два…',
  THREE_FOUR: '…Три, четыре…',
  IS_THIS_A_PARTY: 'И это вы называете вечеринкой?',
  GET_OUT: 'Убирайся прочь!',
  FORGETFULNESS: 'Забывчивость',
  CHAIN_REACTION: 'Цепная реакция',
  LETS_BE_FRIENDS: 'Давай дружить?',
  BLIND_DATE: 'Свидание вслепую',
  OOPS: 'Чупс!',
  JUST_BETWEEN_US: 'Только между нами…',
  CONFESSION_TIME: 'Время признаний',
}
