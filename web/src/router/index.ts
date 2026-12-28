import { createRouter, createWebHistory } from 'vue-router'
import { useSession } from '../stores/session'
import AppLayout from '../layouts/AppLayout.vue'
import LoginView from '../views/LoginView.vue'

const router = createRouter({
  scrollBehavior: () => ({ top: 0 }),
  history: createWebHistory(),
  routes: [
    { path: '/login', name: 'login', component: LoginView },
    {
      path: '/', component: AppLayout,
      children: [
        { path: 'portal', component: () => import('../views/portal/PortalHome.vue') },
        { path: 'portal/vehicles', component: () => import('../views/portal/PortalHome.vue') },
        { path: 'portal/:section(offers|help|news|messages)', component: () => import('../views/portal/PortalInfo.vue') },
        { path: 'portal/book', component: () => import('../views/portal/order/BookingView.vue') },
        { path: 'portal/orders', component: () => import('../views/portal/order/OrdersView.vue') },
        { path: 'admin/orders', meta: { admin: true }, component: () => import('../views/portal/order/OrdersView.vue') },
        { path: 'admin/tasks', meta: { admin: true }, component: () => import('../views/admin/workflow/TasksView.vue') },
        { path: 'admin/dashboard', meta: { admin: true }, component: () => import('../views/dashboard/DashboardView.vue') },
        { path: 'admin', meta: { admin: true }, component: () => import('../views/admin/AdminHome.vue') },
      ],
    },
    { path: '/:pathMatch(.*)*', redirect: '/' },
  ],
})

router.beforeEach(to => {
  const { user } = useSession()
  if (!user) return to.name === 'login' ? true : { name: 'login' }
  if (to.name === 'login' || to.path === '/') return user.role === 'ADMIN' ? '/admin' : '/portal'
  if (to.meta.admin && user.role !== 'ADMIN') return '/portal'
})

export default router
