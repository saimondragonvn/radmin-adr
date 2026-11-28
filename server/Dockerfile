FROM node:20-alpine
WORKDIR /app
COPY package.json ./
COPY src ./src
ENV HTTP_PORT=8080
ENV UDP_PORT=41820
ENV HOST=0.0.0.0
EXPOSE 8080/tcp
EXPOSE 41820/udp
CMD ["node", "src/index.js"]
