FROM amazoncorretto:25.0.5-al2023
WORKDIR /usr/src/ab2d-events
ADD build/libs/*.jar /usr/src/ab2d-events/ab2d-event.jar

RUN yum update -y --security

CMD java \
    -XX:+UseContainerSupport \
    -jar ab2d-event.jar

EXPOSE 8050
