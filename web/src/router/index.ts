import { createRouter, createWebHistory } from 'vue-router'
import { useSession } from '../stores/session'
import AppLayout from '../layouts/AppLayout.vue'
import LoginView from '../views/LoginView.vue'
import RegisterView from '../views/RegisterView.vue'

const router = createRouter({
  scrollBehavior: () => ({ top: 0 }),
  history: createWebHistory(),
  routes: [
    { path: '/login', name: 'login', component: LoginView },
    { path: '/register', name: 'register', component: RegisterView },
    {
      path: '/', component: AppLayout,
      children: [
        { path: 'portal', component: () => import('../views/portal/PortalHome.vue') },
        { path: 'portal/vehicles', component: () => import('../views/portal/PortalHome.vue') },
        { path: 'portal/license', component: () => import('../views/portal/user/LicenseView.vue'),
          beforeEnter: () => useSession().user?.role === 'USER' || '/portal/profile' },
        { path: 'portal/profile', component: () => import('../views/portal/user/ProfileView.vue') },
        { path: 'portal/member', component: () => import('../views/portal/user/MemberCenterView.vue') },
        { path: 'portal/news', meta: { public: true }, component: () => import('../views/portal/PortalInfo.vue') },
        { path: 'portal/news/:id', meta: { public: true }, component: () => import('../views/portal/news/NewsDetailView.vue') },
        { path: 'portal/:section(offers|help|messages)', component: () => import('../views/portal/PortalInfo.vue') },
        { path: 'portal/book', component: () => import('../views/portal/order/BookingView.vue') },
        { path: 'portal/orders', component: () => import('../views/portal/order/OrdersView.vue') },
        { path: 'portal/trip/:id', component: () => import('../views/portal/TripView.vue') },
        { path: 'admin/stores', meta: { admin: true, branch: true }, component: () => import('../views/admin/StoreDesk.vue') },
        { path: 'admin/transfers', meta: { admin: true, branch: true }, component: () => import('../views/admin/TransferView.vue') },
        { path: 'admin/orders', meta: { admin: true, branch: true }, component: () => import('../views/portal/order/OrdersView.vue') },
        { path: 'admin/tasks', meta: { admin: true, branch: true }, component: () => import('../views/admin/workflow/TasksView.vue') },
        { path: 'admin/users', meta: { admin: true }, component: () => import('../views/admin/user/UsersView.vue') },
        { path: 'admin/licenses', meta: { admin: true }, component: () => import('../views/admin/user/LicenseReviewView.vue') },
        { path: 'admin/service-requests', meta: { admin: true, branch: true }, component: () => import('../views/admin/ServiceRequestsView.vue') },
        { path: 'admin/news', meta: { admin: true }, component: () => import('../views/admin/news/AdminNewsView.vue') },
        { path: 'admin/files', meta: { admin: true, branch: true }, component: () => import('../views/admin/user/FileUploadView.vue') },
        { path: 'admin/dashboard', meta: { admin: true, branch: true }, component: () => import('../views/dashboard/DashboardView.vue') },
        { path: 'admin/vehicles', meta: { admin: true, branch: true }, component: () => import('../views/admin/vehicle/VehicleAdminView.vue') },
        { path: 'admin/store-config', meta: { admin: true }, component: () => import('../views/admin/store/StoreConfigView.vue') },
        { path: 'admin/pricing', meta: { admin: true }, component: () => import('../views/admin/pricing/PricingRuleView.vue') },
        { path: 'admin', meta: { admin: true, branch: true }, component: () => import('../views/admin/AdminHome.vue') },
      ],
    },
    { path: '/:pathMatch(.*)*', redirect: '/' },
  ],
})

router.beforeEach(to => {
  const { user } = useSession()
  if (!user) return to.name === 'login' || to.name === 'register' || to.meta.public ? true : { name: 'login' }
  if (to.name === 'login' || to.name === 'register' || to.path === '/') {
    return user.role === 'ADMIN' ? '/admin' : '/portal'
  }
  if (to.meta.admin && user.role !== 'ADMIN') return '/portal'
  if (to.meta.admin && user.storeId && !to.meta.branch) return '/admin/stores'
})

export default router
