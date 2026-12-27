import { contextRange, createRouteContext, orderContext } from '../../../common-fe/src/utils/routeContext.js'

const { routeHash, readContext } = createRouteContext({
  fields: ['teamId', 'requestId', 'model', 'from', 'to'],
})

export { contextRange, orderContext, readContext, routeHash }
