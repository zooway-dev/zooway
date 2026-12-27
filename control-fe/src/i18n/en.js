import common from './en/common.js'
import navigation from './en/navigation.js'
import firstModel from './en/firstModel.js'
import portalSetup from './en/portalSetup.js'
import workspace from './en/workspace.js'
import accounts from './en/accounts.js'
import catalog from './en/catalog.js'
import quickConnect from './en/quickConnect.js'
import quickDelivery from './en/quickDelivery.js'
import routing from './en/routing.js'
import billing from './en/billing.js'
import pricing from './en/pricing.js'
import observability from './en/observability.js'
import operations from './en/operations.js'
import settings from './en/settings.js'
import demoOnly from './en/demoOnly.js'

// Each domain keeps the original Chinese key next to its English translation.
// The same key used by multiple domains belongs in common.
export const english = Object.assign({},
  common, navigation, workspace, firstModel, portalSetup, accounts, catalog, quickConnect, quickDelivery, routing,
  billing, pricing, observability, operations, settings,
)

// Allow direct Node tests to see demo keys without shipping them in live builds.
if (typeof __DEMO_BUILD__ === 'undefined' || __DEMO_BUILD__) Object.assign(english, demoOnly)
