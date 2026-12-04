.PHONY: up down test lab-1 lab-2

up:
	docker compose up -d --build

down:
	docker compose down

test:
	mvn -f api/pom.xml test

lab-1:
	docker compose down -v
	docker compose up -d --build --wait
	@echo "Checking liveness probe (/health/live)..."
	@live_body=$$(curl -fsS http://localhost:8080/health/live); \
		echo "$$live_body"; \
		echo "$$live_body" | grep -q '"status":"UP"' || (echo "Liveness check failed" && exit 1)
	@echo "Checking readiness probe (/health/ready)..."
	@ready_body=$$(curl -fsS http://localhost:8080/health/ready); \
		echo "$$ready_body"; \
		echo "$$ready_body" | grep -q '"status":"UP"' || (echo "Readiness status not UP" && exit 1); \
		echo "$$ready_body" | grep -q '"db"' || (echo "Readiness missing db component" && exit 1); \
		echo "$$ready_body" | grep -q '"redis"' || (echo "Readiness missing redis component" && exit 1)
	@echo "Running full API test suite..."
	$(MAKE) test
	@echo "Lab 1 verification passed!"

lab-2:
	docker compose down -v
	docker compose up -d --build --wait
	@echo "Checking public liveness probe (/health/live)..."
	@live_body=$$(curl -fsS http://localhost:8080/health/live); \
		echo "$$live_body"; \
		echo "$$live_body" | grep -q '"status":"UP"' || (echo "Liveness check failed" && exit 1)
	@echo "Checking public readiness probe (/health/ready)..."
	@ready_body=$$(curl -fsS http://localhost:8080/health/ready); \
		echo "$$ready_body"; \
		echo "$$ready_body" | grep -q '"status":"UP"' || (echo "Readiness status not UP" && exit 1); \
		echo "$$ready_body" | grep -q '"db"' || (echo "Readiness missing db component" && exit 1); \
		echo "$$ready_body" | grep -q '"redis"' || (echo "Readiness missing redis component" && exit 1)
	@echo "Verifying protected route fails closed without JWT (/lots -> 401)..."
	@unauth_status=$$(curl -sS -o /dev/null -w '%{http_code}' http://localhost:8080/lots); \
		echo "GET /lots (unauthenticated) -> HTTP $$unauth_status"; \
		[ "$$unauth_status" = "401" ] || (echo "Expected 401 on unauthenticated GET /lots, got $$unauth_status" && exit 1)
	@echo "Running full Lab 1 + Lab 2 API test suite..."
	$(MAKE) test
	@echo "Lab 2 verification passed!"
