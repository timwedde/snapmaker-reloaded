<script lang="ts">
  const paths = {
    layers: 'M2 7 12 2l10 5-10 5L2 7ZM2 12l10 5 10-5M2 17l10 5 10-5',
    eye: 'M2 12Q12 -3 22 12Q12 27 2 12ZM15 12a3 3 0 1 1-6 0 3 3 0 0 1 6 0',
    hidden: 'm3 3 18 18M9 5Q17 4 22 12l-3 4M5 8 2 12Q8 21 15 18',
    arrow: 'M4 12h16m-7-7 7 7-7 7',
    up: 'M12 19V5m-7 7 7-7 7 7',
    folder: 'M2 6V4h7l3 3h10v13H2V6ZM3 10h18',
    refresh: 'M4 9a8 8 0 1 1 0 6M4 4v5h5',
    upload: 'M12 16V3m-6 6 6-6 6 6M3 16v5h18v-5',
    pause: 'M7 4h3v16H7zM14 4h3v16h-3z',
    play: 'M6 4v16l13-8z',
    stop: 'M5 5h14v14H5z',
    close: 'M5 5l14 14m0-14L5 19',
    edit: 'M4 16 17 3l4 4L8 20l-5 1zM14 6l4 4',
    trash: 'M3 6h18M9 6V3h6v3m-10 0 1 15h12l1-15M10 10v7m4-7v7',
    nozzle: 'M5 3h14v4H5zM4 10h16v6h-5l-3 4-3-4H4z',
    bed: 'M2 17h20M6 21h12M6 13c4-5-4-5 0-10m6 10c4-5-4-5 0-10m6 10c4-5-4-5 0-10',
    logout: 'M10 4H4v16h6M9 12h12m-5-5 5 5-5 5',
    back: 'M20 12H4m7-7-7 7 7 7',
    sliders: 'M3 6H7M11 6H21M3 17H14M18 17H21M9 4a2 2 0 1 0 0 4a2 2 0 1 0 0 -4M16 15a2 2 0 1 0 0 4a2 2 0 1 0 0 -4',
    power: 'M12 2V11M6 5a9 9 0 1 0 12 0',
    spool: 'M12 4a8 8 0 1 0 0 16a8 8 0 1 0 0-16ZM12 9a3 3 0 1 0 0 6a3 3 0 1 0 0-6Z',
    move: 'M12 3v18M3 12h18M9 6l3-3 3 3M9 18l3 3 3-3M6 9l-3 3 3 3M18 9l3 3-3 3',
    history: 'M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18ZM12 7v5l3 2',
  }
  let { name, size=20 }: {name: keyof typeof paths; size?: number} = $props()
</script>
<svg aria-hidden="true" width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor"
  stroke-width="1.85" stroke-linecap="round" stroke-linejoin="round"><path d={paths[name]}/></svg>
