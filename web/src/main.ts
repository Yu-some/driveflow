import { createApp } from 'vue'
import { createPinia } from 'pinia'
import App from './App.vue'
import router from './router'
import './styles/base.css'
import './styles/orders.css'

createApp(App).use(createPinia()).use(router).mount('#app')
