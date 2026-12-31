<script lang="ts"></script>

<svg viewBox="0 0 240 210" class="printer" aria-hidden="true" fill="none"
  stroke="#979da9" stroke-width="1.6" stroke-linejoin="round" stroke-linecap="round">
  {#snippet tower()}
    <path d="M-79.29 6.30L-65.51 15.34L-65.51 24.46L-79.29 15.42Z" fill="#14171c"/>
    <path d="M-65.51 15.34L-50.25 11.43L-50.25 20.55L-65.51 24.46Z" fill="#21252b"/>
    <path d="M-79.29 6.30L-64.03 2.39L-50.25 11.43L-65.51 15.34Z" fill="#343841"/>
    <path d="M-74.10 -76.52L-65.62 -70.96L-65.62 12.95L-74.10 7.39Z" fill="#14171c"/>
    <path d="M-65.62 -70.96L-55.44 -73.57L-55.44 10.35L-65.62 12.95Z" fill="#21252b"/>
    <path d="M-74.10 -76.52L-63.92 -79.13L-55.44 -73.57L-65.62 -70.96Z" fill="#343841"/>
    <path d="M-60.53 9.83L-60.53 -69.53" stroke="#545a65" stroke-width="1.15"/>
  {/snippet}

  <g transform="translate(120 139.738) scale(.996877)">
    <path d="M-110.34 -4.18L-37.22 43.81L-37.22 52.01L-110.34 4.03Z" fill="#15181d" stroke="#545a65"/>
    <path d="M-37.22 43.81L110.34 6L110.34 14.21L-37.22 52.01Z" fill="#23262d" stroke="#545a65"/>
    <path d="M-110.34 -4.18L37.22 -41.98L110.34 6L-37.22 43.81Z" fill="#101216" stroke="#545a65"/>

    <!-- The bed sits between identical towers, drawn back to front. -->
    <g transform="translate(130.599 -33.459)">
      {@render tower()}
    </g>
    <path d="M-89.57 -13.04L-20.68 32.16L-20.68 36.72L-89.57 -8.48Z" fill="#16181d"/>
    <path d="M-20.68 32.16L89.57 3.92L89.57 8.48L-20.68 36.72Z" fill="#262933"/>
    <path d="M-89.57 -13.04L20.68 -41.28L89.57 3.92L-20.68 32.16Z" fill="#202329"/>
    <path d="M-89.57 -13.04L20.68 -41.28L89.57 3.92L-20.68 32.16Z" fill="#14171b" stroke="#d2d3d5" stroke-width="1.8"/>
    <path d="M-61.48,-19.75L6.35,24.75 M-71.50,-1.96L37.05,-29.77 M-33.91,-26.81L33.91,17.69 M-54.28,9.34L54.28,-18.47 M-6.35,-33.87L61.48,10.63 M-37.05,20.64L71.50,-7.17" stroke="#42474f" stroke-width="1.25"/>
    <path d="M-9.43 -2.52L12.61 -8.17L26.39 0.87L4.34 6.52Z" fill="#0b0c0e" stroke="#ff571e" stroke-width="2.4"/>
    <path d="M-9.43 -5.98L12.61 -11.63L26.39 -2.59L4.34 3.06Z" fill="#0b0c0e" stroke="#ff571e" stroke-width="2.4"/>
    <path d="M-9.43 -9.45L12.61 -15.10L26.39 -6.06L4.34 -0.41Z" fill="#0b0c0e" stroke="#ff571e" stroke-width="2.4"/>
    {@render tower()}

    <path d="M-74.10 -85.64L-65.62 -80.08L-65.62 -70.96L-74.10 -76.52Z" fill="#14171c"/>
    <path d="M-65.62 -80.08L75.16 -116.15L75.16 -107.02L-65.62 -70.96Z" fill="#21252b"/>
    <path d="M-74.10 -85.64L66.68 -121.71L75.16 -116.15L-65.62 -80.08Z" fill="#343841"/>
    <path d="M-63.92 -47.68L-59.15 -44.55L-59.15 -36.34L-63.92 -39.47Z" fill="#191d22" stroke="#d2d3d5" stroke-width="1.55"/>
    <path d="M-59.15 -44.55L78.23 -79.75L78.23 -71.54L-59.15 -36.34Z" fill="#25282f" stroke="#d2d3d5" stroke-width="1.55"/>
    <path d="M-63.92 -47.68L73.46 -82.88L78.23 -79.75L-59.15 -44.55Z" fill="#40444c" stroke="#d2d3d5" stroke-width="1.55"/>
    <path d="M2.12 -38.52L6.89 -35.39L6.89 -28.10L2.12 -31.22Z" fill="#d53e0b" stroke="#ff571e" stroke-width="1.25"/>
    <path d="M6.89 -35.39L15.37 -37.56L15.37 -30.27L6.89 -28.10Z" fill="#ff571e" stroke="#ff571e" stroke-width="1.25"/>
    <path d="M2.12 -38.52L10.60 -40.69L15.37 -37.56L6.89 -35.39Z" fill="#ff895f" stroke="#ff571e" stroke-width="1.25"/>
    <path d="M-8.16 -65.67L2.97 -58.37L2.97 -31L-8.16 -38.30Z" fill="#d53e0b" stroke="#ff571e" stroke-width="1.25"/>
    <path d="M2.97 -58.37L26.71 -64.45L26.71 -37.09L2.97 -31Z" fill="#ff571e" stroke="#ff571e" stroke-width="1.25"/>
    <path d="M-8.16 -65.67L15.58 -71.75L26.71 -64.45L2.97 -58.37Z" fill="#ff895f" stroke="#ff571e" stroke-width="1.25"/>
    <path d="M6.36 -53.76L23.32 -58.11" stroke="#ffba99" stroke-width="1.8"/>
  </g>
</svg>

<style>
  .printer{display:block;width:100%;height:100%;max-height:230px;container-type:inline-size}
  @container (max-width: 165px){path{stroke-width:2.4}}
</style>
