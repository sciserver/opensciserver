.PHONY: helm all build java clean publish-images images docs
all: build

docs:
	cd docs && make html epub

build: java python

java:
	cd components/java && ./gradlew :racm:modelJar && ./gradlew build

python:
	cd components/python && make

clean:
	cd components/java && ./gradlew clean
	cd docs && make clean
	cd helm && rm -rf build

VTAG=$(shell git describe --tags --always --dirty)
REPO=sciserver
IMAGE_COMPONENTS=fileservice compute racm login-portal fileservice-bootstrapper sciquery compm test-service
IMAGE_TARGETS=$(addsuffix .image,$(IMAGE_COMPONENTS))
DOCKER_BUILD_OPTS=--platform linux/amd64
test-service.image: export SOURCE_REPOSITORY := $(SOURCE_REPOSITORY)
$(IMAGE_TARGETS):
	$(if $(filter test-service.image,$@),@test -n "$$SOURCE_REPOSITORY" || { echo "SOURCE_REPOSITORY is required; export the source repository URL or pass SOURCE_REPOSITORY=... to make." >&2; exit 1; })
	cd components/java/$(subst .image,,$@) && docker build $(DOCKER_BUILD_OPTS) $(if $(filter test-service.image,$@),--build-arg SOURCE_REPOSITORY) -t $(REPO)/$(subst .image,,$@):$(VTAG) .
keystone.image:
	cd components/keystone-image && docker build $(DOCKER_BUILD_OPTS) -t $(REPO)/keystone:$(VTAG) .
dashboard-build.image:
	cd components/ui/dashboard && docker build $(DOCKER_BUILD_OPTS) -t $(REPO)/dashboard-build:$(VTAG) -f Dockerfile-configure .
dashboard.image:
	cd components/ui/dashboard && docker build $(DOCKER_BUILD_OPTS) -t $(REPO)/dashboard:$(VTAG) -f Dockerfile-run .
web.image:
	cd components/ui/web && docker build $(DOCKER_BUILD_OPTS) -t $(REPO)/web:$(VTAG) .
graphql.image:
	cd components/ui/graphql && docker build $(DOCKER_BUILD_OPTS) -t $(REPO)/graphql:$(VTAG) .
rendersvc.image: python
	cd components/python/rendersvc && docker build $(DOCKER_BUILD_OPTS) -t $(REPO)/rendersvc:$(VTAG) -f docker/Dockerfile .
toy-compute.image: export SOURCE_REPOSITORY := $(SOURCE_REPOSITORY)
toy-compute.image:
	@test -n "$$SOURCE_REPOSITORY" || { echo "SOURCE_REPOSITORY is required." >&2; exit 1; }
	cd tests/integration/toydata/compute/image && docker build $(DOCKER_BUILD_OPTS) --build-arg SOURCE_REPOSITORY -t $(REPO)/toy-compute:$(VTAG) .
integration-tests.image:
	cd tests/integration && docker build $(DOCKER_BUILD_OPTS) -t $(REPO)/integration-tests:$(VTAG) .

PUSH_TARGETS=$(addsuffix .push,$(IMAGE_COMPONENTS)) keystone.push dashboard.push dashboard-build.push web.push graphql.push rendersvc.push integration-tests.push toy-compute.push
HASHTAG=$(shell git rev-parse --short=7 HEAD)
%.push: %.image
	docker tag $(REPO)/$(subst .push,,$@):$(VTAG) $(REPO)/$(subst .push,,$@):$(HASHTAG)
	docker push $(REPO)/$(subst .push,,$@):$(VTAG)
	docker push $(REPO)/$(subst .push,,$@):$(HASHTAG)

images: $(IMAGE_TARGETS) integration-tests.image toy-compute.image

publish-images: $(PUSH_TARGETS)

helm:
	cd helm && ./build.sh $(REPO) $(VTAG)
