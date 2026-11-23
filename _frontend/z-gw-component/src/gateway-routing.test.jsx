// Run with the existing Vitest CLI: --globals --environment jsdom.
import React, {act} from 'react'
import {createRoot} from 'react-dom/client'
import {MemoryRouter, Route, Routes, useLocation} from 'react-router-dom'
import {routes} from './pages-manifest'
import GwApp from './pages/GwApp'
import RouteDetail from './pages/RouteDetail'

const api = vi.hoisted(() => ({listRoutes: vi.fn(), routeStats: vi.fn(), route: vi.fn()}))
vi.mock('./services/api', () => ({gwApi: api, gwErrorText: String, predicateText: String}))
vi.mock('./pages/HomePage', () => ({default: () => null}))
vi.mock('./pages/LoginPage', () => ({default: () => null}))
vi.mock('./pages/Instance', () => ({default: () => null}))
vi.mock('./pages/GwInstance', () => ({default: () => null}))
vi.mock('./pages/Metrics', () => ({default: () => null}))
vi.mock('./pages/ComponentDoc.jsx', () => ({default: () => null}))
vi.mock('@ant-design/icons', () => ({
    ReloadOutlined: () => null, ArrowLeftOutlined: () => null, AppstoreOutlined: () => null,
    ClusterOutlined: () => null, DashboardOutlined: () => null, HomeOutlined: () => null, ReadOutlined: () => null,
}))
vi.mock('antd', () => {
    const Box = ({children}) => <div>{children}</div>
    return {
        Alert: ({message}) => <div role="alert">{message}</div>,
        Button: ({children, onClick}) => <button onClick={onClick}>{children}</button>,
        Card: ({children, extra}) => <div>{extra}{children}</div>,
        Col: Box, Row: Box, Space: Box, Tag: Box, Statistic: () => null, Descriptions: () => null,
        Input: {Search: () => null},
        Table: ({dataSource, columns}) => <div>{dataSource.map((row, i) => <div key={i}>{columns[0].render(row[columns[0].dataIndex])}</div>)}</div>,
    }
})
vi.mock('@yuku123/z-frontend-common/ui', () => ({
    EmptyState: () => null,
    PageHeader: ({title, extra}) => <header>{title}{extra}</header>,
}))

let container, root
const id = 'route /?中文#'
function Location() {
    return <output>{useLocation().pathname}</output>
}
beforeEach(() => {
    globalThis.IS_REACT_ACT_ENVIRONMENT = true
    vi.resetAllMocks()
    api.listRoutes.mockResolvedValue([{id, uri: 'http://example.test'}])
    api.routeStats.mockResolvedValue({total: 1})
    api.route.mockResolvedValue({id, predicates: [], filters: []})
    container = document.createElement('div')
    document.body.append(container)
    root = createRoot(container)
})
afterEach(async () => {
    await act(async () => root.unmount())
    container.remove()
})

async function roundTrip(prefix, content) {
    await act(async () => root.render(
        <MemoryRouter initialEntries={[`${prefix}/routes`]}>
            <Location />{content}
        </MemoryRouter>,
    ))
    await act(async () => container.querySelector('a').click())
    expect(container.querySelector('output').textContent).toBe(`${prefix}/routes/${encodeURIComponent(id)}`)
    expect(api.route).toHaveBeenCalledWith(id)
    expect(container.querySelector('header').textContent).toContain(id)
    await act(async () => [...container.querySelectorAll('button')].find(b => b.textContent === '返回列表').click())
    expect(container.querySelector('output').textContent).toBe(`${prefix}/routes`)
    expect(container.querySelector('a').textContent).toBe(id)
}

it('registers the existing detail component and round-trips standalone routes', async () => {
    expect(routes.find(r => r.path === '/z-gw/routes/:id').Component).toBe(RouteDetail)
    await roundTrip('/z-gw', <Routes>{routes.map(r => <Route key={r.path} path={r.path} Component={r.Component} />)}</Routes>)
})

it('preserves the default /gw embedded host', async () => {
    await roundTrip('/gw', <Routes><Route path="/gw/*" element={<GwApp />} /></Routes>)
})

it.each(['/workbench/gateway', ''])('supports configurable host root %s and a trailing slash', async prefix => {
    await roundTrip(prefix, <Routes><Route path={`${prefix}/*`} element={<GwApp basePath={`${prefix}/`} />} /></Routes>)
})

it('opens a standalone detail URL directly', async () => {
    await act(async () => root.render(
        <MemoryRouter initialEntries={[`/z-gw/routes/${encodeURIComponent(id)}`]}>
            <Routes>{routes.map(r => <Route key={r.path} path={r.path} Component={r.Component} />)}</Routes>
        </MemoryRouter>,
    ))
    expect(api.route).toHaveBeenCalledWith(id)
    expect(container.querySelector('header').textContent).toContain(id)
})
