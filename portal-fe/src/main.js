import { createApp } from 'vue'
import { installIconTips } from '../../common-fe/src/utils/iconTips.js'
import './styles/base.css'
import '../../common-fe/src/styles/element-theme.css'
import App from './App.vue'
import '../../common-fe/src/styles/composition.css'

const app = createApp(App)
app.onUnmount(installIconTips())
app.mount('#app')
