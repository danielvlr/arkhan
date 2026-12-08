# ---- deps: Node with the exact dependency versions from package-lock.json.
FROM node:22-alpine AS deps
WORKDIR /build
COPY package.json package-lock.json ./
RUN npm ci --no-audit --no-fund

# ---- test: `docker build --target test web` runs the component tests inside a container.
FROM deps AS test
COPY . .
RUN npm test

# ---- build: type-check and produce the static files.
FROM deps AS build
COPY . .
RUN npm run build

# ---- runtime: nginx serving the static files and forwarding /api to the backend.
# Node is not in the final image; it is only needed to build.
FROM nginx:1.28-alpine AS runtime
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /build/dist /usr/share/nginx/html
EXPOSE 80
