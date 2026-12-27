<script setup lang="ts">
const paths: Record<string, string> = {
  home:'M2 11 12 3l10 8M5 9v12h5v-7h4v7h5V9',
  layers:'M2 7l10-5 10 5-10 5zM2 12l10 5 10-5M2 17l10 5 10-5',
  info:'M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0M12 11v6m0-10v.4',
  clock:'M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0M12 6v6l4 2',
  pin:'M20 10q0 5-8 12Q4 15 4 10a8 8 0 1 1 16 0M15 10a3 3 0 1 1-6 0 3 3 0 1 1 6 0',
  coins:'M3 6a9 3.5 0 1 1 18 0 9 3.5 0 1 1-18 0M3 6v12a9 3.5 0 0 0 18 0V6M3 12a9 3.5 0 0 0 18 0',
  clipboard:'M9 5H5a2 2 0 0 0-2 2v13q0 2 2 2h14q2 0 2-2V7a2 2 0 0 0-2-2h-4M9 2h6v5H9zM8 12h8m-8 5h5',
  tick:'M4 12l5 5L20 6',
  cross:'M6 6l12 12M6 18 18 6',
  close:'M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0M9 9l6 6m-6 0 6-6',
  wallet:'M4 6l13-4v4M4 6h16v15H4q-2 0-2-2V8q0-2 2-2M21 11h-6a2.5 2.5 0 0 0 0 5h6z',
  car:'M2 16v-4l2-2 3-5h10l3 5 2 2v4h-2m-4 0H8m-4 0H2m2-6h16 M8 16a2 2 0 1 1-4 0 2 2 0 1 1 4 0 M20 16a2 2 0 1 1-4 0 2 2 0 1 1 4 0',
  logo:'M1 15v-3l2-2 4-4h9l4 5 3 1v5h-2m-5 0H8m-5 0H1m4-6h15 M8 17a2.5 2.5 0 1 1-5 0 2.5 2.5 0 1 1 5 0 M21 17a2.5 2.5 0 1 1-5 0 2.5 2.5 0 1 1 5 0',
  van:'M2 17V6h14l5 6v5h-2M15 17H8m-4 0H2 M3 12h18M14 6v6M8 6v6 M8 17a2 2 0 1 1-4 0 2 2 0 1 1 4 0M19 17a2 2 0 1 1-4 0 2 2 0 1 1 4 0',
  grid:'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z',
  search:'M18 10.5a7.5 7.5 0 1 1-15 0 7.5 7.5 0 1 1 15 0M16 16l6 6',
  bell:'M4 17h16l-2-4V9a6 6 0 0 0-12 0v4zM10 20q2 3 4 0M12 2v1',
  person:'M16 8a4 4 0 1 1-8 0 4 4 0 1 1 8 0M4 21a8 7 0 0 1 16 0',
  down:'M5 9l7 7 7-7',arrow:'M3 12h17m-6-7 7 7-7 7',
  check:'M21 11v1a9 9 0 1 1-5-8M8 11l4 4 9-10',
  heart:'M12 21C9 18 2 14 2 8.5 2 3 9 1 12 6c3-5 10-3 10 2.5C22 14 15 18 12 21Z',
  shield:'M12 2l9 4v6q0 6-9 10-9-4-9-10V6Z M8 12l3 3 5-6',
  tag:'M3 12 13 2h8v9L11 21zM17 6h.1M9 11l4 4',
  bolt:'M14 2 4 14h7l-1 8 10-13h-7z',
  support:'M3 15v-4a9 9 0 0 1 18 0v5q0 5-7 5h-2M3 12h4v6H4l-1-2zm18 0h-4v6h3l1-2z',
  order:'M5 3h14v19l-3-2-4 2-4-2-3 2zM9 8h6M9 12h6M9 16h3'
}
defineProps<{ name: string }>()
</script>

<template>
  <svg class="icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"
    stroke-linejoin="round" stroke-linecap="round" aria-hidden="true">
    <path :d="paths[name]" />
  </svg>
</template>
