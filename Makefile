.PHONY: up down test lab-1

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
