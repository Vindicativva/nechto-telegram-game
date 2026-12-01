import type { HandCard } from '../types/game'

const types: Record<string, string> = {
  EVENT: 'Событие',
  ACTION: 'Действие',
  DEFENSE: 'Защита',
  OBSTACLE: 'Препятствие',
  PANIC: 'Паника',
  INFECTION: 'Заражение',
  THE_THING: 'Роль',
}

// The initial deal DTO sends registry entries without effect text.
const reference: Record<string, [type: string, effect: string]> = {
  THE_THING: ['THE_THING', 'Заразите или выведите из игры всех людей. Эта карта остаётся у вас до конца партии.'],
  INFECTION: ['INFECTION', 'Заражение происходит при получении карты от Нечто в обмене. Добор из колоды сам по себе роль не меняет.'],
  FLAMETHROWER: ['ACTION', 'Выведите из игры соседа, если между вами нет препятствия. Цель может защититься картой «Никакого шашлыка!».'],
  ANALYSIS: ['ACTION', 'Выбранный сосед показывает всю свою руку только вам.'],
  AXE: ['ACTION', 'Снимите карантин с себя или соседа либо уберите дверь между вами.'],
  SUSPICION: ['ACTION', 'Посмотрите случайную карту у соседа и верните её ему.'],
  WHISKEY: ['ACTION', 'Откройте свою руку всем участникам.'],
  PERSEVERANCE: ['ACTION', 'Доберите три карты событий, оставьте одну, остальные сбросьте. Затем сыграйте или сбросьте карту с руки.'],
  LOOK_AROUND: ['ACTION', 'Разверните порядок ходов. Сосед для обмена тоже изменится.'],
  CHANGE_PLACES: ['ACTION', 'Поменяйтесь местами с соседом, если обмену местами не мешают карантин или дверь.'],
  RUN_AWAY: ['ACTION', 'Обменяйтесь местами с любым игроком вне карантина. Двери не мешают этой карте.'],
  SEDUCTION: ['ACTION', 'Обменяйтесь картой с любым игроком вне карантина и завершите ход.'],
  FEAR: ['DEFENSE', 'Отклоните обмен. Вы можете посмотреть предложенную карту перед тем, как вернуть её владельцу.'],
  IM_FINE_HERE: ['DEFENSE', 'Останьтесь на своём месте, если другой игрок применил к вам карту смены мест.'],
  NO_THANKS: ['DEFENSE', 'Откажитесь от предложенной карты и отмените обмен.'],
  MISSED: ['DEFENSE', 'Передайте очередь обмена следующему игроку. Препятствие между вами отменяет обмен.'],
  NO_BARBECUE: ['DEFENSE', 'Отмените действие «Огнемёта» против вас.'],
  QUARANTINE: ['OBSTACLE', 'На три своих хода выбранный игрок изолирован. Он добирает и сбрасывает карты, пропускает обмен и не разыгрывает события.'],
  LOCKED_DOOR: ['OBSTACLE', 'Поставьте преграду между собой и соседом. Она блокирует обмен и действия через эту границу.'],
}

export function describeCard(card: HandCard) {
  const entry = Object.hasOwn(reference, card.code) ? reference[card.code] : undefined
  const type = card.type === 'EVENT' && entry ? entry[0] : card.type
  return {
    type: Object.hasOwn(types, type) ? types[type] : type,
    effect: card.description?.trim() || entry?.[1] || 'Описание эффекта пока недоступно.',
  }
}
