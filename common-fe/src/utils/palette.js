// Light scales from @ant-design/colors 7.2.1, darkest last.
// https://ant.design/docs/spec/colors/
export const COLOR_SCALES = Object.freeze({
  red: Object.freeze(['#fff1f0', '#ffccc7', '#ffa39e', '#ff7875', '#ff4d4f', '#f5222d', '#cf1322', '#a8071a', '#820014', '#5c0011']),
  volcano: Object.freeze(['#fff2e8', '#ffd8bf', '#ffbb96', '#ff9c6e', '#ff7a45', '#fa541c', '#d4380d', '#ad2102', '#871400', '#610b00']),
  orange: Object.freeze(['#fff7e6', '#ffe7ba', '#ffd591', '#ffc069', '#ffa940', '#fa8c16', '#d46b08', '#ad4e00', '#873800', '#612500']),
  gold: Object.freeze(['#fffbe6', '#fff1b8', '#ffe58f', '#ffd666', '#ffc53d', '#faad14', '#d48806', '#ad6800', '#874d00', '#613400']),
  yellow: Object.freeze(['#feffe6', '#ffffb8', '#fffb8f', '#fff566', '#ffec3d', '#fadb14', '#d4b106', '#ad8b00', '#876800', '#614700']),
  lime: Object.freeze(['#fcffe6', '#f4ffb8', '#eaff8f', '#d3f261', '#bae637', '#a0d911', '#7cb305', '#5b8c00', '#3f6600', '#254000']),
  green: Object.freeze(['#f6ffed', '#d9f7be', '#b7eb8f', '#95de64', '#73d13d', '#52c41a', '#389e0d', '#237804', '#135200', '#092b00']),
  cyan: Object.freeze(['#e6fffb', '#b5f5ec', '#87e8de', '#5cdbd3', '#36cfc9', '#13c2c2', '#08979c', '#006d75', '#00474f', '#002329']),
  blue: Object.freeze(['#e6f4ff', '#bae0ff', '#91caff', '#69b1ff', '#4096ff', '#1677ff', '#0958d9', '#003eb3', '#002c8c', '#001d66']),
  geekblue: Object.freeze(['#f0f5ff', '#d6e4ff', '#adc6ff', '#85a5ff', '#597ef7', '#2f54eb', '#1d39c4', '#10239e', '#061178', '#030852']),
  purple: Object.freeze(['#f9f0ff', '#efdbff', '#d3adf7', '#b37feb', '#9254de', '#722ed1', '#531dab', '#391085', '#22075e', '#120338']),
  magenta: Object.freeze(['#fff0f6', '#ffd6e7', '#ffadd2', '#ff85c0', '#f759ab', '#eb2f96', '#c41d7f', '#9e1068', '#780650', '#520339']),
})

// Data marks need 3:1 contrast against the chart surface. Labels use the text tokens.
export const CHART_COLORS = Object.freeze({
  blue: COLOR_SCALES.blue[5],
  green: COLOR_SCALES.green[6],
  orange: COLOR_SCALES.orange[6],
  geekblue: COLOR_SCALES.geekblue[5],
  purple: COLOR_SCALES.purple[4],
  cyan: COLOR_SCALES.cyan[6],
  magenta: COLOR_SCALES.magenta[5],
  lime: COLOR_SCALES.lime[7],
  gold: COLOR_SCALES.gold[7],
  red: COLOR_SCALES.red[5],
  volcano: COLOR_SCALES.volcano[6],
  yellow: COLOR_SCALES.yellow[8],
  neutral: '#636366',
  paper: '#ffffff',
})

export const CHART_PALETTE = Object.freeze([
  CHART_COLORS.blue, CHART_COLORS.green, CHART_COLORS.orange, CHART_COLORS.geekblue, CHART_COLORS.purple,
  CHART_COLORS.cyan, CHART_COLORS.magenta, CHART_COLORS.lime, CHART_COLORS.gold, CHART_COLORS.neutral,
])
